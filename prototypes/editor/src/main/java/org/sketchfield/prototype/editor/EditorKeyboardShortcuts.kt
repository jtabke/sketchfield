package org.sketchfield.prototype.editor

import android.view.KeyEvent
import org.sketchfield.core.canvas.SymmetryGuide
import org.sketchfield.core.ink.InkStyle

/** Hardware Bluetooth / folio keyboard shortcut dispatcher extracted from EditorActivity. */
internal object EditorKeyboardShortcuts {
    interface Host {
        val page: EditorPage
        val focusMode: Boolean
        fun undo()
        fun redo()
        fun selectBrush(style: InkStyle)
        fun toggleEraser()
        fun toggleLasso()
        fun toggleShapeTool()
        fun toggleTextTool()
        fun toggleRuler()
        fun setFocusMode(enabled: Boolean)
        fun overview()
        fun onRulerOrSymmetryDismissed()
    }

    fun handleKeyDown(keyCode: Int, event: KeyEvent, host: Host): Boolean {
        val ctrl = event.isCtrlPressed || event.isMetaPressed
        val page = host.page
        if (ctrl && keyCode == KeyEvent.KEYCODE_Z) {
            if (event.isShiftPressed) host.redo() else host.undo()
            return true
        }
        if (ctrl && keyCode == KeyEvent.KEYCODE_Y) {
            host.redo()
            return true
        }
        if (!ctrl && !event.isAltPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_1 -> { host.selectBrush(InkStyle.FINELINER); return true }
                KeyEvent.KEYCODE_2 -> { host.selectBrush(InkStyle.PEN); return true }
                KeyEvent.KEYCODE_3 -> { host.selectBrush(InkStyle.PENCIL); return true }
                KeyEvent.KEYCODE_4 -> { host.selectBrush(InkStyle.BRUSH); return true }
                KeyEvent.KEYCODE_5 -> { host.selectBrush(InkStyle.HIGHLIGHTER); return true }
                KeyEvent.KEYCODE_E -> { host.toggleEraser(); return true }
                KeyEvent.KEYCODE_L -> { host.toggleLasso(); return true }
                KeyEvent.KEYCODE_S -> { host.toggleShapeTool(); return true }
                KeyEvent.KEYCODE_T -> { host.toggleTextTool(); return true }
                KeyEvent.KEYCODE_R -> { host.toggleRuler(); return true }
                KeyEvent.KEYCODE_F -> { host.setFocusMode(!host.focusMode); return true }
                KeyEvent.KEYCODE_0 -> { host.overview(); return true }
                KeyEvent.KEYCODE_ESCAPE -> {
                    when {
                        page.strokeSelection.hasSelection -> page.strokeSelection.clearSelection()
                        page.ruler.visible -> {
                            page.ruler.visible = false
                            host.onRulerOrSymmetryDismissed()
                        }
                        page.symmetry.active -> {
                            page.symmetry.mode = SymmetryGuide.Mode.OFF
                            host.onRulerOrSymmetryDismissed()
                        }
                        host.focusMode -> host.setFocusMode(false)
                        else -> return false
                    }
                    return true
                }
            }
        }
        return false
    }
}
