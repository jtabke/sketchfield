#!/usr/bin/env python3
"""Compare two local sf-pen replies from one uninterrupted standalone reference trial."""
import argparse
import re
from pathlib import Path


# Android 12 framework headers. The 2c80c23 Activity itself prints ONE task= line, no PID.
COMPONENT = 'org.sketchfield.probe.booxlab/org.sketchfield.probe.BooxLabActivity'
TASK = re.compile(r'TASK \S+ id=([0-9]+) userId=[0-9]+')
ACTIVITY = re.compile(rf'ACTIVITY {re.escape(COMPONENT)} ([0-9a-f]+) pid=([1-9][0-9]*|\(not running\))')
SETUP = ('requested=reference target=window reader=sdk active=true stopped=false reason=none fallback=none '
         'featureMask=3 helperCreated=true helperInput=true helperRender=true')
STAGES = {
    'Window tip': ('windowTipDown',),
    'Sheet tip': ('androidTipDown', 'androidTipMove', 'androidTipUp'),
    'Android helper feed (handled is not an SDK point)': ('fed', 'handled'),
    'SF pen (independent of Android feed)': ('sdkActivePoints', 'sdkBegin', 'sdkMove', 'sdkList', 'sdkListPoints', 'sdkEnd'),
    'Eraser (not pen ink)': ('windowEraserDown', 'androidEraserDown', 'eraseBegin', 'eraseMove', 'eraseList', 'eraseEnd'),
    'Interruption': ('cancels', 'discardedDrafts'),
    'Committed vectors': ('strokes', 'listStrokes', 'samples'),
    'Handoff': ('penUpRefresh', 'surfacePosts', 'finalPosts'),
}
COUNTERS = tuple(key for stage in STAGES.values() for key in stage)
MARKERS = ('finalDrawnThrough', 'finalPostedThrough')
STATE = ('down', 'awaitingLiftPost', 'hwui')


def sheet(line):
    if not line.startswith('task='):
        raise ValueError('Missing sf-pen line for a running activity.')
    row = {}
    for token in line.split():
        key, sep, value = token.partition('=')
        if not sep or not value or key in row:
            raise ValueError('Malformed or duplicate sf-pen field.')
        row[key] = value
    for key in ('task', 'session', 'epoch', *COUNTERS, *MARKERS):
        if not re.fullmatch(r'[0-9]{1,19}', row.get(key, '')):
            raise ValueError(f'Missing or invalid {key}.')
        row[key] = int(row[key])
    for key in ('resumed', 'focus', *STATE):
        if row.get(key) not in ('true', 'false'):
            raise ValueError(f'Missing or invalid {key}.')
    return row


def focused(report):
    lines = iter(line.strip() for line in report.splitlines() if line.strip())
    selected = []
    records, sessions = set(), set()
    task = None
    for line in lines:
        if line.startswith('TASK '):
            header = TASK.fullmatch(line)
            if not header:
                raise ValueError('Unrecognized TASK header.')
            task = header[1]
            line = next(lines, '')  # further activities can share this TASK header
        activity = ACTIVITY.fullmatch(line)
        if not activity:
            raise ValueError('Expected the lab ACTIVITY header with pid; cannot identify the process.')
        record, pid = activity.groups()
        if pid == '(not running)':
            continue
        row = sheet(next(lines, ''))
        if task is not None and task != str(row['task']):
            raise ValueError('Framework TASK and sf-pen task disagree.')
        instance = (pid, row['session'])
        if record in records or instance in sessions:
            raise ValueError('Duplicate activity record or session in one reply.')
        records.add(record)
        sessions.add(instance)
        if row['resumed'] == row['focus'] == 'true':
            selected.append(((pid, record), row))

    # Check uniqueness BEFORE checking mode, attachment or counts. Never pick the best-looking row.
    if len(selected) != 1:
        raise ValueError(f'Expected exactly one resumed and focused sheet; found {len(selected)}.')
    identity, row = selected[0]
    for field in SETUP.split():
        key, expected = field.split('=')
        if row.get(key) != expected:
            raise ValueError(f'Focused sheet does not report {field}.')
    if 'helper' in row or row['surfacePosts'] != 0:
        raise ValueError('Inconsistent helper or holder posts for the reference window.')
    if not row['finalPostedThrough'] <= row['finalDrawnThrough'] <= row['strokes']:
        raise ValueError('Final-frame marker exceeds the drawn or committed stroke count.')
    return identity, row


def compare(before, after):
    activity, a = focused(before)
    other, b = focused(after)
    if activity != other:
        raise ValueError('ACTIVITY pid or record changed.')
    for key in ('task', 'session', 'epoch'):
        if a[key] != b[key]:
            raise ValueError(f'{key} changed; not the same sheet and reader attachment.')
    if a['down'] == 'true' or a['awaitingLiftPost'] == 'true':
        raise ValueError('Before report already has a draft or pending lift.')
    for key in (*COUNTERS, *MARKERS):
        if b[key] < a[key]:
            raise ValueError(f'{key} decreased; not a comparable interval.')

    out = [f"Resumed + focused at both reads: task={a['task']} session={a['session']} epoch={a['epoch']}.",
           f'Setup at both reads (requested mask, queried helper flags; not delivery): {SETUP}',
           'Sheet counters: +interval delta / cumulative after total']
    for label, keys in STAGES.items():
        out.append(f'  {label}: ' + ' '.join(f'{k}=+{b[k] - a[k]}/{b[k]}' for k in keys))
    for label, keys in [('Committed stroke counts', ('strokes', *MARKERS)), ('State', STATE)]:
        out.append(f'{label} (before -> after): ' + ' '.join(f'{k}={a[k]}->{b[k]}' for k in keys))
    out += ['finalDrawnThrough: included in View draw; finalPostedThrough: acknowledged by HWUI frame commit.',
            'Without HWUI the View does not register that callback. finalPosts counts marker advances, not strokes.',
            'Visible panel ink (live or settled): not measured by sf-pen.']
    return '\n'.join(out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('before', type=Path)
    parser.add_argument('after', type=Path)
    args = parser.parse_args()
    try:
        if args.before.samefile(args.after):
            raise ValueError('Need two separate replies, not one file twice.')
        print(compare(args.before.read_text(encoding='utf-8'), args.after.read_text(encoding='utf-8')))
    except (OSError, UnicodeError):
        parser.exit(1, 'Unscorable: cannot read both local text replies.\n')
    except ValueError as error:
        parser.exit(1, f'Unscorable: {error}\n')


if __name__ == '__main__':
    main()
