package org.sketchfield.probe

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView
import java.io.FileDescriptor
import java.io.PrintWriter

/** Separate debug application ID; a raw mode must be requested explicitly at launch. */
class BooxLabActivity : Activity() {
    private lateinit var sheet: TrialSheet
    private val session = SystemClock.elapsedRealtimeNanos() // ephemeral activity instance, not a device ID
    private var windowTipDowns = 0L; private var windowEraserDowns = 0L
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val label = TextView(this).apply {
            setTextColor(Color.BLACK)
            isSingleLine = true
            val pad = (8 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val mode = TrialMode.parse(intent.getStringExtra("mode"))
        if (mode == null) {
            label.text = getString(R.string.boox_mode, "unknown mode: use surface, raw-off, raw-on or reference")
            setContentView(label)
            return
        }
        sheet = TrialSheet(this, mode) { label.text = getString(R.string.boox_mode, it) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(label)
            addView(sheet.view, LinearLayout.LayoutParams(-1, 0, 1f))
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val tool = ev.getToolType(ev.actionIndex)
            if (tool == MotionEvent.TOOL_TYPE_STYLUS) windowTipDowns++
            else if (tool == MotionEvent.TOOL_TYPE_ERASER) windowEraserDowns++
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (args?.firstOrNull() == "sf-pen" && ::sheet.isInitialized) {
            writer.println("task=$taskId session=$session windowTipDown=$windowTipDowns windowEraserDown=$windowEraserDowns " +
                sheet.diagnostics())
        } else super.dump(prefix, fd, writer, args)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::sheet.isInitialized) sheet.windowFocus(hasFocus)
    }

    override fun onResume() {
        super.onResume()
        if (::sheet.isInitialized) sheet.foreground(true)
    }

    override fun onPause() {
        if (::sheet.isInitialized) sheet.foreground(false)
        super.onPause()
    }
}
