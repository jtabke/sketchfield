package org.sketchfield.prototype.editor

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Floating E Ink reference image overlay pinned over the editor canvas.
 * Completely independent from [org.sketchfield.core.document.StrokeDocument] — never saved into
 * document history or PNG/SVG/PDF exports. Supports 1-finger drag repositioning, S/M/L sizing, and 1-tap close.
 */
internal class ReferenceImagePin(
    private val host: FrameLayout,
    private val onClosed: () -> Unit = {},
) {
    private enum class CardSize(val label: String, val widthDp: Int) {
        SMALL("S", 180),
        MEDIUM("M", 260),
        LARGE("L", 360),
    }

    private var card: LinearLayout? = null
    private var imageView: ImageView? = null
    private var sizeButton: TextView? = null
    private var bitmap: Bitmap? = null
    private var sizeMode = CardSize.MEDIUM
    private var loadToken = 0

    val isVisible: Boolean get() = card != null

    fun loadFromUri(resolver: ContentResolver, uri: Uri, onFailure: () -> Unit) {
        val token = ++loadToken
        val ctx = host.context
        loader.execute {
            val decoded = decodeDownscaled(resolver, uri, MAX_BITMAP_EDGE)
            main.post {
                if (token != loadToken) {
                    decoded?.recycle()
                    return@post
                }
                if (decoded == null) {
                    onFailure()
                } else {
                    showBitmap(ctx, decoded)
                }
            }
        }
    }

    fun dismiss() {
        loadToken++
        card?.let { host.removeView(it) }
        card = null
        imageView = null
        sizeButton = null
        bitmap?.recycle()
        bitmap = null
        onClosed()
    }

    private fun showBitmap(context: Context, bmp: Bitmap) {
        val prev = bitmap
        bitmap = bmp
        prev?.recycle()

        if (card == null) {
            val container = buildCard(context)
            card = container
            val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
            val widthPx = dp(context, sizeMode.widthDp)
            val pad = dp(context, 16)
            lp.leftMargin = (host.width - widthPx - pad).coerceAtLeast(pad)
            lp.topMargin = pad
            host.addView(container, lp)
        }
        imageView?.setImageBitmap(bmp)
        applySize(context)
    }

    private fun buildCard(context: Context): LinearLayout {
        val ink = context.getColor(R.color.editor_ink)
        val dividerColor = context.getColor(R.color.editor_divider)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.eink_dialog_background)
            isClickable = true
            isFocusable = false
            val pad = dp(context, 2)
            setPadding(pad, pad, pad, pad)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 10), dp(context, 2), dp(context, 4), dp(context, 2))
        }
        val title = TextView(context).apply {
            setText(R.string.reference_pin_title)
            textSize = 12f
            setTextColor(ink)
            paint.isFakeBoldText = true
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val sizeBtn = TextView(context).apply {
            text = sizeMode.label
            textSize = 12f
            setTextColor(ink)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.editor_action_background)
            contentDescription = context.getString(R.string.reference_pin_resize)
            setOnClickListener {
                sizeMode = when (sizeMode) {
                    CardSize.SMALL -> CardSize.MEDIUM
                    CardSize.MEDIUM -> CardSize.LARGE
                    CardSize.LARGE -> CardSize.SMALL
                }
                text = sizeMode.label
                applySize(context)
            }
        }
        sizeButton = sizeBtn
        header.addView(sizeBtn, LinearLayout.LayoutParams(dp(context, 32), dp(context, 30)))

        val closeBtn = TextView(context).apply {
            text = "×"
            textSize = 16f
            setTextColor(ink)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.editor_action_background)
            contentDescription = context.getString(R.string.reference_pin_close)
            setOnClickListener { dismiss() }
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(context, 32), dp(context, 30)))
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 34)))

        root.addView(View(context).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1).coerceAtLeast(1)))

        val img = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            setBackgroundColor(context.getColor(R.color.editor_paper))
        }
        imageView = img
        root.addView(img, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 1-finger drag on either header title or image body repositions the card cleanly inside host.
        var dragStartX = 0f
        var dragStartY = 0f
        var startLeft = 0
        var startTop = 0
        val dragListener = View.OnTouchListener { _, event ->
            val lp = root.layoutParams as? FrameLayout.LayoutParams ?: return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    dragStartY = event.rawY
                    startLeft = lp.leftMargin
                    startTop = lp.topMargin
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - dragStartX).roundToInt()
                    val dy = (event.rawY - dragStartY).roundToInt()
                    val maxLeft = (host.width - root.width).coerceAtLeast(0)
                    val maxTop = (host.height - root.height).coerceAtLeast(0)
                    lp.leftMargin = (startLeft + dx).coerceIn(0, maxLeft)
                    lp.topMargin = (startTop + dy).coerceIn(0, maxTop)
                    root.layoutParams = lp
                    true
                }
                else -> true
            }
        }
        title.setOnTouchListener(dragListener)
        img.setOnTouchListener(dragListener)
        return root
    }

    private fun applySize(context: Context) {
        val root = card ?: return
        val img = imageView ?: return
        val bmp = bitmap ?: return
        val targetW = dp(context, sizeMode.widthDp).coerceAtMost((host.width * 0.72f).roundToInt().coerceAtLeast(dp(context, 160)))
        val aspect = bmp.height.toFloat() / bmp.width.coerceAtLeast(1).toFloat()
        val maxH = (host.height * 0.55f).roundToInt().coerceAtLeast(dp(context, 140))
        val targetH = (targetW * aspect).roundToInt().coerceIn(dp(context, 80), maxH)
        img.layoutParams = LinearLayout.LayoutParams(targetW, targetH)
        val lp = root.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            lp.width = targetW + dp(context, 4)
            lp.leftMargin = lp.leftMargin.coerceIn(0, (host.width - lp.width).coerceAtLeast(0))
            lp.topMargin = lp.topMargin.coerceIn(0, (host.height - targetH - dp(context, 40)).coerceAtLeast(0))
            root.layoutParams = lp
        }
        sizeButton?.text = sizeMode.label
    }

    private fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val MAX_BITMAP_EDGE = 720
        val loader = Executors.newSingleThreadExecutor { Thread(it, "reference-pin") }
        val main = Handler(Looper.getMainLooper())

        fun decodeDownscaled(resolver: ContentResolver, uri: Uri, maxEdge: Int): Bitmap? {
            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                val longest = max(bounds.outWidth, bounds.outHeight)
                while (longest / sample > maxEdge * 2) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
                val curLongest = max(raw.width, raw.height)
                if (curLongest <= maxEdge) {
                    raw
                } else {
                    val scale = maxEdge.toFloat() / curLongest.toFloat()
                    val scaled = Bitmap.createScaledBitmap(
                        raw,
                        (raw.width * scale).roundToInt().coerceAtLeast(1),
                        (raw.height * scale).roundToInt().coerceAtLeast(1),
                        true,
                    )
                    if (scaled !== raw) raw.recycle()
                    scaled
                }
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }
}
