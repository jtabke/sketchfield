"""Invented Android 12 headers and 2c80c23 sf-pen lines. No device captures."""
import unittest

from sf_pen import compare


LAB = 'org.sketchfield.probe.booxlab/org.sketchfield.probe.BooxLabActivity'
HELPER = 'featureMask=3 helperCreated=true helperInput=true helperRender=true'
LINE = ('task=21 session=900 windowTipDown=0 windowEraserDown=0 '
        'epoch=0 resumed=true focus=true requested=reference target=window reader=sdk '
        'active=true stopped=false reason=none fallback=none ' + HELPER + ' '
        'androidTipDown=0 androidTipMove=0 androidTipUp=0 androidEraserDown=0 '
        'fed=0 handled=0 sdkActivePoints=0 sdkBegin=0 sdkMove=0 sdkList=0 sdkListPoints=0 sdkEnd=0 '
        'penUpRefresh=0 eraseBegin=0 eraseMove=0 eraseList=0 eraseEnd=0 cancels=0 discardedDrafts=0 '
        'strokes=0 listStrokes=0 samples=0 down=false scale=1.0 surfacePosts=0 finalDrawnThrough=0 '
        'finalPostedThrough=0 finalPosts=0 hwui=true awaitingLiftPost=false')


def block(pid=401, record='d01', **changes):
    line = LINE if changes.get('reader', 'sdk') == 'sdk' else LINE.replace(HELPER, 'helper=none')
    row = dict(token.split('=') for token in line.split())
    assert changes.keys() <= row.keys()
    row.update(changes)
    return (f"TASK 10042:org.sketchfield.probe.booxlab id={row['task']} userId=0\n"
            f'  ACTIVITY {LAB} {record} pid={pid}\n' + ' '.join(f'{k}={v}' for k, v in row.items()) + '\n')


STALE = block(record='d02', task=20, session=800, epoch=3, requested='surface', target='holder', reader='none',
              resumed='false', focus='false', active='false', windowTipDown=7, androidTipDown=7, androidTipUp=7,
              strokes=7, samples=14, surfacePosts=8, finalDrawnThrough=7, finalPostedThrough=7, finalPosts=7)
FEED = dict(windowTipDown=1, androidTipDown=1, androidTipMove=2, androidTipUp=1, fed=4, handled=4)


class PenDeltaTest(unittest.TestCase):
    def test_stale_seven_strokes_never_belong_to_focused_helper_feed(self):
        result = compare(block() + STALE, STALE + block(**FEED))
        for part in ('task=21 session=900 epoch=0', 'windowTipDown=+1/1', 'androidTipMove=+2/2',
                     'fed=+4/4 handled=+4/4', 'sdkBegin=+0/0', 'sdkEnd=+0/0', 'strokes=+0/0',
                     'finalPostedThrough=0->0'):
            self.assertIn(part, result)
        with self.assertRaisesRegex(ValueError, 'found 0'):
            compare(block(), STALE)

    def test_require_one_unambiguous_foreground_sheet_before_selecting_mode(self):
        for after in (block() + block(), block() + block(task=22, record='d03', session=901),
                      block() + STALE.replace('resumed=false focus=false', 'resumed=true focus=true'),
                      block() + STALE.replace('d02 pid=', 'd01 pid='),
                      block(focus='false'), block(resumed='false'), block().replace(' focus=true', ''),
                      block() + STALE.replace('focus=false', 'focus=unknown'), block() + 'focus=false',
                      block().replace('focus=true', 'focus=false focus=true')):
            with self.subTest(after=after), self.assertRaises(ValueError):
                compare(block(), after)

    def test_require_matching_lab_header_process_task_session_and_epoch(self):
        for after in (LINE, block().replace(' pid=401', ''), block().replace(LAB, 'other/.Activity'),
                      block().replace(' id=21', ' id=20'), block(pid=402), block(record='d02'), block(task=22),
                      block(session=910), block(epoch=1), STALE + LINE, block() + block().split('task=21')[0]):
            with self.subTest(after=after), self.assertRaises(ValueError):
                compare(block(), after)

    def test_no_surface_fallback_or_unconfirmed_reference_attachment(self):
        for bad in (block(requested='raw-on', target='holder', reader='android', fallback='not-BOOX'),
                    block(requested='surface', target='holder', reader='android'),
                    block(active='false', stopped='true', reason='not-BOOX', reader='none'),
                    block(active='false', reader='none'), block(featureMask=2), block(helperCreated='false'),
                    block(helperInput='false'), block(helperRender='false')):
            for pair in ((block(), bad), (bad, block())):
                with self.subTest(bad=bad), self.assertRaises(ValueError):
                    compare(*pair)

    def test_no_counter_reset_partial_record_or_open_baseline(self):
        for before, after in ((block(**FEED), block()), (block(), block().replace(' sdkListPoints=0', '')),
                              (block(), block(fed=-1)), (block(down='true', sdkBegin=1), block(sdkBegin=1)),
                              (block(sdkBegin=1, sdkEnd=1, strokes=1, samples=1, finalDrawnThrough=1,
                                     finalPostedThrough=1, finalPosts=1),
                               block(sdkBegin=1, sdkEnd=1, strokes=1, samples=1, finalDrawnThrough=1))):
            with self.subTest(before=before, after=after), self.assertRaises(ValueError):
                compare(before, after)

    def test_sf_callbacks_do_not_require_android_and_end_need_not_commit(self):
        for delta in (dict(sdkBegin=1, sdkMove=2, down='true'), dict(sdkBegin=1, sdkEnd=1)):
            result = compare(block(), block(**delta))
            for part in ('fed=+0/0', 'sdkBegin=+1/1', 'strokes=+0/0', f"down=false->{delta.get('down', 'false')}"):
                self.assertIn(part, result)

    def test_eraser_feed_and_callbacks_remain_separate_from_pen(self):
        result = compare(block(), block(windowEraserDown=1, androidEraserDown=1, fed=4, handled=4,
                                        eraseBegin=1, eraseMove=2, eraseList=1, eraseEnd=1))
        for part in ('windowTipDown=+0/0', 'windowEraserDown=+1/1', 'eraseBegin=+1/1',
                     'eraseEnd=+1/1', 'sdkBegin=+0/0', 'strokes=+0/0'):
            self.assertIn(part, result)

    def test_new_vector_is_not_a_draw_post_or_panel_result(self):
        # Nonzero baseline: positive old markers must not be credited to the new stroke.
        one = dict(sdkBegin=1, sdkEnd=1, strokes=1, samples=1, finalDrawnThrough=1)
        two = dict(sdkBegin=2, sdkEnd=2, sdkList=1, sdkListPoints=3, strokes=2, listStrokes=1, samples=4)
        for hwui, drawn, posted, pending in [('true', 1, 1, 'true'), ('true', 2, 1, 'false'),
                                             ('false', 2, 0, 'false'), ('true', 2, 2, 'false')]:
            initial_post = int(hwui == 'true')
            before = block(**one, hwui=hwui, finalPostedThrough=initial_post, finalPosts=initial_post)
            after = block(**two, hwui=hwui, finalDrawnThrough=drawn, finalPostedThrough=posted,
                          finalPosts=posted, awaitingLiftPost=pending)
            with self.subTest(hwui=hwui, drawn=drawn, posted=posted):
                result = compare(before, after)
                for part in ('strokes=+1/2', 'listStrokes=+1/1', 'samples=+3/4', f'finalDrawnThrough=1->{drawn}',
                             f'finalPostedThrough={initial_post}->{posted}', f'finalPosts=+{posted - initial_post}/{posted}',
                             f'awaitingLiftPost=false->{pending}', f'hwui={hwui}->{hwui}', 'not measured by sf-pen'):
                    self.assertIn(part, result)

    def test_report_and_errors_do_not_echo_unselected_or_arbitrary_text(self):
        private = 'PRIVATE-TEXT'
        self.assertNotIn(private, compare(block(), (STALE + block()).rstrip() + ' unrelated=' + private))
        with self.assertRaises(ValueError) as caught:
            compare(block(), block(fallback=private))
        self.assertNotIn(private, str(caught.exception))


if __name__ == '__main__':
    unittest.main()
