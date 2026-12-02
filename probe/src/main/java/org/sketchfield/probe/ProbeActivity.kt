package org.sketchfield.probe

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import java.io.FileDescriptor
import java.io.PrintWriter

class ProbeActivity : Activity() {
    private lateinit var sheet: ProbeView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sheet = ProbeView(this)
        val pad = (8 * resources.displayMetrics.density).toInt()
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(TextView(context).apply {
                setText(R.string.instructions)
                setTextColor(Color.BLACK)
                textSize = 16f
                setPadding(pad, pad, pad, pad)
            })
            addView(sheet, LinearLayout.LayoutParams(-1, 0, 1f))
        })
    }

    // Android delivers targeted "dumpsys activity <component> ..." requests on the UI thread.
    // No broadcast receiver, filesystem permission, on-screen timer or service is needed.
    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (args?.firstOrNull() != "sf-latency") {
            super.dump(prefix, fd, writer, args)
            return
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0 ||
            args.size != 3 || !args[2].matches(Regex("[0-9a-f]{32}"))) {
            writer.println("SF_LATENCY_V1 ERROR expected debug probe and start/stop with a session ID")
            return
        }
        val id = args[2]
        when (args[1]) {
            "start" -> {
                val context = sheet.timingContext()
                if (context == null) {
                    writer.println("SF_LATENCY_V1 ERROR bring the probe to the foreground and lift all pointers")
                } else {
                    sheet.timings = ActionTimings(id)
                    writer.println("SF_LATENCY_V1 START $id $context")
                }
            }
            "stop" -> {
                val recorder = sheet.timings
                if (recorder == null || recorder.session != id) {
                    writer.println("SF_LATENCY_V1 ERROR session interrupted or replaced; repeat the run")
                } else {
                    sheet.timings = null
                    if (sheet.gestureActive) {
                        writer.println("SF_LATENCY_V1 ERROR stopped mid-gesture; repeat and lift before stopping")
                    } else {
                        recorder.dump(writer)
                    }
                }
            }
            else -> writer.println("SF_LATENCY_V1 ERROR expected start or stop")
        }
    }

    override fun onPause() {
        sheet.timings = null // Don't splice samples across pause, rotation or a recreated surface.
        sheet.cancelInteraction()
        super.onPause()
    }
}
