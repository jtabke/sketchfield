package org.sketchfield.probe

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import java.io.FileDescriptor
import java.io.PrintWriter

/** Separate debug application ID; a raw mode must be requested explicitly at launch. */
class BooxLabActivity : Activity() {
    private lateinit var sheet: TrialSheet
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val label = TextView(this).apply {
            setTextColor(Color.BLACK)
            isSingleLine = true
            val pad = (8 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val mode = intent.getStringExtra("mode") ?: "surface"
        if (mode !in setOf("surface", "raw-off", "raw-on")) {
            label.text = getString(R.string.boox_mode, "unknown mode: use surface, raw-off or raw-on")
            setContentView(label)
            return
        }
        sheet = TrialSheet(this, mode) { label.text = getString(R.string.boox_mode, it) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(label)
            addView(sheet, LinearLayout.LayoutParams(-1, 0, 1f))
        })
    }

    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (args?.firstOrNull() == "sf-pen" && ::sheet.isInitialized) writer.println(sheet.diagnostics())
        else super.dump(prefix, fd, writer, args)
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
