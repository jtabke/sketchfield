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
        rows = ['pen_down,0,1,2,1,3,4']
        a = parsed(rows)
        for b in [dict(a, context={'workload': 'other'}), parsed(rows, dropped=1), parsed(rows, canceled_strokes=1), parsed([]),
                  parsed(rows + ['pen_up,2,3,3,0,0,0'])]:
            with self.subTest(run=b), self.assertRaises(ValueError):
                self.compare(a, b)
        with self.assertRaisesRegex(ValueError, 'coverage'):
            self.compare(a, a, 3)
        with self.assertRaisesRegex(ValueError, 'uptime'):
            latency.summarize(parsed(['pen_down,9,4,3,1,5,8']))

    def test_regression_gate_uses_delta_not_an_optical_budget(self):
        def run(extra):
            return parsed([f'pen_down,{t},{t+1},{t+2},{i+1},{t+3},{t+4+extra}'
                           for i, t in enumerate(range(0, 400, 10))], draws=40)
        self.compare(run(0), run(3), 3)
        with self.assertRaisesRegex(ValueError, 'exceeds 3 ms for: pen_down'):
            self.compare(run(0), run(4), 3)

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
