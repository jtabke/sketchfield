"""Host-side checks use invented timestamps; none are device performance measurements."""
import argparse
import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path

import latency


SESSION = 'a' * 32
HEADER = ','.join(latency.COLUMNS)


def payload(rows, draws=2, dropped=0, canceled_strokes=0):
    return '\n'.join(['TASK ...', '  ACTIVITY ...',
                      f'{latency.TAG} BEGIN {SESSION} {len(rows)} {dropped} {draws} {canceled_strokes}', HEADER,
                      *rows, f'{latency.TAG} END {SESSION}'])


def parsed(rows, **kwargs):
    return dict(schema=latency.SCHEMA, context={'workload': 'synthetic'}, apk_sha256='a' * 64,
                **latency.packet(payload(rows, **kwargs), 'BEGIN', SESSION))


class ReportTest(unittest.TestCase):
    def setUp(self):
        d = tempfile.TemporaryDirectory()
        self.dir = Path(d.name)
        self.addCleanup(d.cleanup)
        self.log = io.StringIO()
        self.enter_output = contextlib.redirect_stdout(self.log)
        self.enter_output.__enter__()
        self.addCleanup(self.enter_output.__exit__, None, None, None)

    def test_targeted_packet_ignores_framework_preamble_but_requires_complete_matching_session(self):
        row = 'pen_down,0,2,3,1,4,7'
        dump = payload([row])
        self.assertEqual(latency.packet(dump, 'BEGIN', SESSION)['events'][0]['draw_end_ms'], 7)
        for bad in (dump.rsplit('\n', 1)[0], dump.replace(f'END {SESSION}', 'END other'),
                    dump.replace(f'{SESSION} 1 0', f'{SESSION} 4 0'), dump + '\n' + dump,
                    'No activities match', latency.TAG + ' ERROR session interrupted'):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                latency.packet(bad, 'BEGIN', SESSION)

    def test_nearest_rank_and_coalescing(self):
        self.assertEqual(latency.percentile(list(range(1, 21)), 95), 19)
        run = parsed(['pen_move,1,2,3,1,4,6', 'pen_move,2,2,3,1,4,6',
                      'pen_up,3,3,3,-1,0,0', 'pen_down,4,4,4,0,0,0'])
        tails, incomplete = latency.summarize(run)
        self.assertEqual(tails, {'pen_move': (5, 1)})  # two inputs, one draw
        self.assertTrue(incomplete)
        self.assertIn('pending: 1; canceled before draw: 1', self.log.getvalue())

    def compare(self, a, b, limit=None):
        before, after = self.dir/'before.json', self.dir/'after.json'
        before.write_text(json.dumps(a))
        after.write_text(json.dumps(b))
        latency.report(argparse.Namespace(before=before, after=after, max_regression_ms=limit))

    def test_comparison_requires_matched_conditions_and_complete_coverage(self):
        rows = ['pen_down,0,1,2,1,3,4', 'pen_up,5,6,6,2,7,8']
        a = parsed(rows)
        for b in [dict(a, context={'workload': 'other'}), parsed(rows, dropped=1), parsed(rows, canceled_strokes=1), parsed([]),
                  parsed(rows + ['pen_down,9,9,9,0,0,0']), parsed(rows + ['pen_down,9,9,9,-1,0,0'])]:
            with self.subTest(run=b), self.assertRaises(ValueError):
                self.compare(a, b)
        with self.assertRaisesRegex(ValueError, 'coverage'):
            self.compare(a, a, 3)
        with self.assertRaisesRegex(ValueError, 'uptime'):
            latency.summarize(parsed(['pen_down,9,4,3,1,5,8']))

    @staticmethod
    def dots(count, extra=0, with_move=False):
        rows = []
        for i in range(count):
            t = 30 * i
            rows.append(f'pen_down,{t},{t+1},{t+2},{2*i+1},{t+3},{t+4+extra}')
            if with_move:
                rows.append(f'pen_move,{t+10},{t+11},{t+12},{2*i+2},{t+23},{t+24+extra}')
            rows.append(f'pen_up,{t+20},{t+21},{t+22},{2*i+2},{t+23},{t+24+extra}')
        return parsed(rows, draws=2*count)

    def test_regression_gate_uses_delta_not_an_optical_budget(self):
        self.compare(self.dots(40), self.dots(40, extra=3), 3)
        with self.assertRaisesRegex(ValueError, 'exceeds 3 ms for: pen_down'):
            self.compare(self.dots(40), self.dots(40, extra=4), 3)

    def test_fewer_or_unfinished_contacts_cannot_win_a_matched_comparison(self):
        # Both have ≥40 draws per action: a faster candidate that lost a dot still isn't a win.
        with self.assertRaisesRegex(ValueError, 'contact'):
            self.compare(self.dots(41, extra=2), self.dots(40), 0)
        unfinished = self.dots(41)
        unfinished['events'].pop()
        with self.assertRaisesRegex(ValueError, 'contact'):
            self.compare(unfinished, unfinished)

    def test_different_move_batching_is_not_a_missing_contact(self):
        before, after = self.dots(40, with_move=True), self.dots(40, with_move=True)
        after['events'].pop(1)
        self.compare(before, after)

    def optical(self, header, rows):
        path = self.dir/'optical.csv'
        path.write_text('run_id,session,path,preset,trial,' + header + '\n' + '\n'.join(rows))
        latency.optical(argparse.Namespace(csv=path))

    def test_optical_scoring_separates_unscorable_and_missing_responses(self):
        self.optical('action,input_frame,visible_frame,fps,occluded', [
            'r,1,A,normal,1,pan_start,10,16,240,0', 'r,1,A,normal,2,pan_start,,,240,1',
            'r,1,A,normal,3,pan_start,20,,240,0', 'r,1,N,normal,1,pan_start,20,20,240,0'])
        self.assertIn('scored=1 occluded=1 no_response=1 p50=25.0 p95=25.0', self.log.getvalue())
        self.assertIn('scored=1 occluded=0 no_response=0 p50=0.0', self.log.getvalue())

    def trail(self, rows, band=(90, 110)):
        path = self.dir/'trail.csv'
        header = 'run_id,session,path,preset,trial,fps,occluded,start_frame,end_frame,travel_mm,gap_mm'
        path.write_text(header + '\n' + '\n'.join(rows))
        latency.trail(argparse.Namespace(csv=path, speed_mm_s=band))

    def test_moving_gap_is_scored_at_measured_speed_not_camera_frame_duration(self):
        # 5 mm in 12 frames at 240 fps = 100 mm/s; a 1.5 mm gap estimates 15 ms of lag.
        self.trail(['r,1,A,Speed,1,240,0,20,32,5,1.5', 'r,1,A,Speed,2,240,1,,,,',
                    'r,1,A,Speed,3,240,0,20,32,5,', 'r,1,A,Speed,4,240,0,20,32,7,0.5',
                    'r,1,N,Speed,1,240,0,20,32,5,0'])
        self.assertIn('scored=1 occluded=1 no_trail=1 off_speed=1 speed=100.0–100.0 mm/s '
                      'p50=15.0 p95=15.0 max=15.0 ms', self.log.getvalue())
        self.assertIn('scored=1 occluded=0 no_trail=0 off_speed=0 speed=100.0–100.0 mm/s '
                      'p50=0.0 p95=0.0', self.log.getvalue())

    def test_no_in_band_visible_trail_is_not_a_zero_ms_result(self):
        self.trail(['r,1,N,Speed,1,240,0,20,32,5,', 'r,1,A,Speed,1,240,0,20,32,1,0'])
        self.assertEqual(self.log.getvalue().count('scored=0'), 2)
        self.assertNotIn('p95=', self.log.getvalue())

    def test_trail_rejects_invalid_video_and_speed_band(self):
        prefix = 'r,1,A,Speed,1,240,0,'
        good = prefix + '20,32,5,1.5'
        for rows in ([good, good], [], [prefix + '20,20,5,1.5'], [prefix + '-1,0,5,1.5'],
                     [prefix + '20,32,0,1.5'], [prefix + '20,32,inf,1.5'],
                     [prefix + '20,32,5,nan'], [prefix + '20,32,5,-0.2']):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                self.trail(rows)
        for band in ((0, 100), (120, 90), (100, float('inf')), (float('nan'), 100)):
            with self.subTest(band=band), self.assertRaises(ValueError):
                self.trail([good], band)

    def test_legacy_contact_csv_and_invalid_video_inputs(self):
        header = 'contact_frame,first_mark_frame,fps,occluded,note'
        good = 'r,1,N,normal,1,2,4,240,0,'
        self.optical(header, [good])
        self.assertIn("'pen_down'", self.log.getvalue())
        for rows in ([good, good], [good.replace('2,4', '4,2')], [good.replace('240', 'nan')]):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                self.optical(header, rows)


if __name__ == '__main__':
    unittest.main()
