#!/usr/bin/env python3
"""Capture a debug probe session, compare app draw timings, or score optical observations."""
import argparse
import csv
import json
import math
import re
import shlex
import subprocess
import time
import uuid
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path


PACKAGE = 'org.sketchfield.probe'
COMPONENT = PACKAGE + '/.ProbeActivity'
TAG = 'SF_LATENCY_V1'
SCHEMA = 'sketchfield.action-latency.v1'
COLUMNS = 'action,event_ms,handler_ms,ready_ms,frame,draw_start_ms,draw_end_ms'.split(',')


def percentile(values, p):
    """Nearest rank, as used by the hardware protocol. Only call with scored observations."""
    return sorted(values)[math.ceil(len(values) * p / 100) - 1]


def adb_shell(serial, *words):
    # adb shell joins its arguments on the device. Quote for that shell, not a host shell.
    proc = subprocess.run(['adb', '-s', serial, 'shell', shlex.join(words)],
                          capture_output=True, text=True, timeout=30, check=True)
    return proc.stdout.strip()


def packet(text, verb, session):
    lines = [line.strip() for line in text.splitlines()]
    tagged = [i for i, line in enumerate(lines) if line.startswith(TAG + ' ')]
    for i in tagged:
        if lines[i].startswith(TAG + ' ERROR '):
            raise ValueError(lines[i])
    verbs = [lines[i].split()[1] for i in tagged]
    expected = ['START'] if verb == 'START' else ['BEGIN', 'END']
    if verbs != expected or lines[tagged[0]].split()[2:3] != [session]:
        raise ValueError('Missing/ambiguous session response. Open one updated debug probe and retry.')
    fields = lines[tagged[0]].split()[3:]
    if verb == 'START':
        width, height, strokes, points, scale = fields
        return dict(width_px=int(width), height_px=int(height), initial_strokes=int(strokes),
                    initial_points=int(points), initial_zoom=float(scale))
    if lines[tagged[1]] != f'{TAG} END {session}':
        raise ValueError('Incomplete or mixed capture; repeat the run.')
    count, dropped, draws, canceled_strokes = map(int, fields)
    reader = csv.DictReader(lines[tagged[0]+1:tagged[1]])
    if reader.fieldnames != COLUMNS:
        raise ValueError('Unrecognized action timing columns.')
    events = []
    for row in reader:
        if None in row or None in row.values():
            raise ValueError('Incomplete action row.')
        events.append({k: (v if k == 'action' else int(v)) for k, v in row.items()})
    if len(events) != count:
        raise ValueError(f'Expected {count} action rows; received {len(events)}.')
    return dict(events=events, dropped=dropped, draws=draws, canceled_strokes=canceled_strokes)


def capture(args):
    if args.output.exists():
        raise ValueError(f'Refusing to overwrite {args.output}')
    if args.seconds is not None and args.seconds < 1:
        raise ValueError('--seconds must be positive')
    if not args.preset.strip() or not args.workload.strip():
        raise ValueError('Specify both the workload and actual refresh preset.')
    args.output.parent.mkdir(parents=True, exist_ok=True)
    session = uuid.uuid4().hex

    def shell(*words):
        return adb_shell(args.serial, *words)

    def command(verb):
        return shell('dumpsys', 'activity', COMPONENT, 'sf-latency', verb, session)

    # Identify the APK actually running, not the state of a possibly different checkout.
    paths = shell('pm', 'path', PACKAGE).splitlines()
    if len(paths) != 1 or not paths[0].startswith('package:'):
        raise ValueError('Install the single debug probe APK before capturing.')
    checksum = shell('sha256sum', paths[0].removeprefix('package:')).split()
    if not checksum or not re.fullmatch('[0-9a-f]{64}', checksum[0]):
        raise ValueError('Could not identify the installed APK.')
    context = dict(model=shell('getprop', 'ro.product.model'),
                   firmware=shell('getprop', 'ro.build.fingerprint'),
                   workload=args.workload, preset=args.preset)
    started = datetime.now(timezone.utc).isoformat()
    context.update(packet(command('start'), 'START', session))
    try:
        print('Recording. Perform the actions, then lift and let the last redraw finish.', flush=True)
        if args.seconds is None:
            input('Press Enter on this host to stop: ')
        else:
            time.sleep(args.seconds)
    finally:
        # Also disarm after EOF or Ctrl-C. A paused/recreated activity rejects the session ID.
        result = command('stop')
    run = dict(schema=SCHEMA, context=context, apk_sha256=checksum[0], started_utc=started,
               session=session, **packet(result, 'BEGIN', session))
    with args.output.open('x', encoding='utf-8') as f:
        json.dump(run, f, separators=(',', ':'), allow_nan=False)
        f.write('\n')
    print(f'Saved {args.output}')
    summarize(run)


def summarize(run):
    if run['schema'] != SCHEMA:
        raise ValueError('Unsupported timing schema')
    counts = Counter()
    groups = defaultdict(list)
    for e in run['events']:
        f = e['frame']
        if f in (0, -1):
            counts['pending' if f == 0 else 'canceled'] += 1
            continue
        stamps = [e[c] for c in ('event_ms', 'handler_ms', 'ready_ms', 'draw_start_ms', 'draw_end_ms')]
        if f < 1 or f > run['draws'] or stamps != sorted(stamps):
            raise ValueError('Invalid frame or non-monotonic uptime; do not compare this run.')
        groups[e['action']].append(e)
    print(f"App clock (ms), event → end of onDraw, NOT panel latency. Draws: {run['draws']}; "
          f"pending: {counts['pending']}; canceled before draw: {counts['canceled']}; "
          f"canceled strokes: {run['canceled_strokes']}; dropped at capacity: {run['dropped']}")
    print('action       events  draws   p50   p95   max   |   p95: event_age handler wait draw')
    tails = {}
    for action, rows in sorted(groups.items()):
        def differences(end, start):
            return [e[end] - e[start] for e in rows]
        totals = differences('draw_end_ms', 'event_ms')
        # Several updates can be reflected in one draw. Count its duration only once per action.
        frames = {e['frame']: e['draw_end_ms'] - e['draw_start_ms'] for e in rows}
        stages = [differences('handler_ms', 'event_ms'), differences('ready_ms', 'handler_ms'),
                  differences('draw_start_ms', 'ready_ms'), list(frames.values())]
        tail = percentile(totals, 95)
        tails[action] = (tail, len(frames))
        print(f'{action:12} {len(rows):6} {len(frames):6} {percentile(totals, 50):5} '
              f'{tail:5} {max(totals):5}   |   ' +
              ' '.join(f'{percentile(s, 95):6}' for s in stages))
    if not groups:
        print('No actions reached a draw; latency not measured.')
    return tails, bool(run['dropped'] or counts['pending'] or counts['canceled'] or run['canceled_strokes'])


def report(args):
    limit = args.max_regression_ms
    if limit is not None and (args.after is None or limit < 0):
        raise ValueError('--max-regression-ms requires two runs and a non-negative tolerance')
    runs = []
    for path in [args.before, args.after]:
        if path is None:
            continue
        run = json.loads(path.read_text(encoding='utf-8'))
        print(f"{path}: APK {run['apk_sha256'][:12]} | {run['context']}")
        tails, incomplete = summarize(run)
        runs.append((run, tails, incomplete))
    if len(runs) == 2:
        (before, a, bad_a), (after, b, bad_b) = runs
        if before['context'] != after['context']:
            raise ValueError('Contexts differ; no matched comparison. Review the runs separately.')
        if bad_a or bad_b or not a or set(a) != set(b):
            raise ValueError('Incomplete/canceled runs or different action coverage; no matched comparison.')
        counts = [Counter(e['action'] for e in run['events']) for run in (before, after)]
        if any(c['pen_down'] != c['pen_up'] for c in counts) or counts[0]['pen_down'] != counts[1]['pen_down']:
            raise ValueError('Unequal or unfinished pen contacts; no matched comparison.')
        print('Change in event → draw-end p95 (after minus before; not a significance test):')
        for action in sorted(a):
            delta = b[action][0] - a[action][0]
            print(f'  {action}: {a[action][0]} → {b[action][0]} ms ({delta:+d} ms)')
        if limit is not None:
            if any(min(a[k][1], b[k][1]) < 40 for k in a):
                raise ValueError('Not enough coverage for a gate: need ≥40 linked draws per action per run.')
            regressions = [k for k in a if b[k][0] - a[k][0] > limit]
            if regressions:
                raise ValueError(f'App p95 increase exceeds {limit} ms for: {", ".join(regressions)}')


def video_trials(reader, required, fixed_action):
    columns = reader.fieldnames or []
    if len(set(columns)) != len(columns) or not {
            'run_id', 'session', 'path', 'preset', 'trial', 'fps', 'occluded', *required} <= set(columns):
        raise ValueError('Expected the video CSV header from docs/latency.md')
    seen = set()
    for row in reader:
        if None in row or None in row.values():
            raise ValueError(f'Incomplete video row on line {reader.line_num}')
        fps = float(row['fps'])
        if not math.isfinite(fps) or fps <= 0 or row['occluded'] not in ('0', '1'):
            raise ValueError(f'Invalid fps/occlusion on line {reader.line_num}')
        action = fixed_action or row['action']
        labels = (row['run_id'], row['session'], row['path'], row['preset'], action)
        trial = (*labels, row['trial'])
        if not all(label.strip() for label in trial) or trial in seen:
            raise ValueError(f'Missing label or duplicate video trial on line {reader.line_num}')
        seen.add(trial)
        yield (*labels, fps), row
    if not seen:
        raise ValueError('No video trials in file')


def video_stats(values):
    if not values:
        return 'not measured'
    return (f'p50={percentile(values, 50):.1f} p95={percentile(values, 95):.1f} '
            f'max={max(values):.1f} ms')


def optical(args):
    # Score manually marked camera frames in their own clock domain, never from Android timestamps.
    with args.csv.open(encoding='utf-8', newline='') as f:
        reader = csv.DictReader(f)
        generic = {'action', 'input_frame', 'visible_frame'} <= set(reader.fieldnames or [])
        start, end = ('input_frame', 'visible_frame') if generic else ('contact_frame', 'first_mark_frame')
        groups = defaultdict(list)
        occluded, missed = Counter(), Counter()
        for key, row in video_trials(reader, (start, end), None if generic else 'pen_down'):
            values = groups[key]
            if row['occluded'] == '1':
                occluded[key] += 1
                continue
            first = int(row[start])
            if first < 0 or (row[end] and int(row[end]) < first):
                raise ValueError(f'Invalid frame order on line {reader.line_num}')
            if not row[end]:
                missed[key] += 1
            else:
                values.append((int(row[end]) - first) * 1000 / key[-1])
    print('Optical input → visible response, ms (separate sessions/paths/presets/actions/fps)')
    for key, values in sorted(groups.items()):
        print(f'{key}: scored={len(values)} occluded={occluded[key]} no_response={missed[key]} {video_stats(values)}')


def trail(args):
    low, high = args.speed_mm_s
    if not (0 < low <= high and math.isfinite(high)):
        raise ValueError('Select a finite, positive speed band in mm/s (MIN ≤ MAX).')
    # One observation per straight, steady-speed trial. Occlusions and misses are not zero lag.
    groups, speeds = defaultdict(list), defaultdict(list)
    occluded, missed, off_speed = Counter(), Counter(), Counter()
    with args.csv.open(encoding='utf-8', newline='') as f:
        reader = csv.DictReader(f)
        required = ('start_frame', 'end_frame', 'travel_mm', 'gap_mm')
        for key, row in video_trials(reader, required, 'moving_tip'):
            values = groups[key]
            if row['occluded'] == '1':
                occluded[key] += 1
                continue
            start, end = int(row['start_frame']), int(row['end_frame'])
            travel = float(row['travel_mm'])
            gap = float(row['gap_mm']) if row['gap_mm'] else None
            if (start < 0 or end <= start or not 0 < travel < math.inf or
                    (gap is not None and not 0 <= gap < math.inf)):
                raise ValueError(f'Invalid frame interval, travel or gap on line {reader.line_num}')
            speed = travel * key[-1] / (end - start)
            if not low <= speed <= high:
                off_speed[key] += 1
                continue
            speeds[key].append(speed)
            if gap is None:
                missed[key] += 1
            else:
                values.append(1000 * gap / speed)
    print(f'Optical moving-tip lag estimate at {low:g}–{high:g} mm/s; not contact latency.')
    for key, values in sorted(groups.items()):
        accepted = speeds[key]
        speed_range = f'{min(accepted):.1f}–{max(accepted):.1f} mm/s' if accepted else 'not measured'
        print(f'{key}: scored={len(values)} occluded={occluded[key]} no_trail={missed[key]} '
              f'off_speed={off_speed[key]} speed={speed_range} {video_stats(values)}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    c = commands.add_parser('capture', help='time actions in the running foreground debug probe')
    c.add_argument('output', type=Path, help='new JSON file, usually under captures/')
    c.add_argument('--serial', required=True, help='exact adb device identifier')
    c.add_argument('--workload', required=True, help='repeatable task and initial scene, e.g. W0-40-dots')
    c.add_argument('--preset', required=True, help='actual device/app refresh preset; not changed by this tool')
    c.add_argument('--seconds', type=int, help='stop after N seconds instead of pressing Enter')
    c.set_defaults(func=capture)
    r = commands.add_parser('report', help='summarize a saved run or compare two matched runs')
    r.add_argument('before', type=Path)
    r.add_argument('after', type=Path, nargs='?')
    r.add_argument('--max-regression-ms', type=int, help='fail if a matched app p95 increases by more than N ms')
    r.set_defaults(func=report)
    v = commands.add_parser('optical', help='score manual video-frame observations (not app timings)')
    v.add_argument('csv', type=Path)
    v.set_defaults(func=optical)
    t = commands.add_parser('trail', help='estimate moving-tip lag from straight, steady-speed video trials')
    t.add_argument('csv', type=Path)
    t.add_argument('--speed-mm-s', nargs=2, type=float, required=True, metavar=('MIN', 'MAX'),
                   help='preselected tip speed band in mm/s, inclusive')
    t.set_defaults(func=trail)
    args = parser.parse_args()
    try:
        args.func(args)
    except subprocess.CalledProcessError as e:
        parser.exit(1, f'adb error: {(e.stderr or e.stdout or str(e)).strip()}\n')
    except (OSError, ValueError, KeyError, TypeError, EOFError, subprocess.TimeoutExpired) as e:
        parser.exit(1, f'Error: {e}\n')
    except KeyboardInterrupt:
        parser.exit(130, 'Capture canceled.\n')


if __name__ == '__main__':
    main()
