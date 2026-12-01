package org.sketchfield.probe

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView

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

    override fun onPause() {
        sheet.cancelInteraction()
        super.onPause()
    }
}
