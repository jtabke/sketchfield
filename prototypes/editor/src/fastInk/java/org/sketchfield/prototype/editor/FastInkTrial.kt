package org.sketchfield.prototype.editor

import android.graphics.Rect
import android.os.Looper
import android.util.Log
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Toast

internal fun editorFastInk(sheet: EditorSheet): EditorFastInk = FastInkTrial(sheet)

/** Only the display path is on trial. Android always owns the samples and the edit. */
private class FastInkTrial(private val sheet: EditorSheet) : EditorFastInk {
    private data class Geometry(val x: Int, val y: Int, val width: Int, val height: Int, val penWidth: Float)
    private data class Frame(val observer: ViewTreeObserver, val callback: Runnable, val geometry: Geometry)
    private class Contact(val priorStrokes: Int) {
        var began = false
        var ended = false
        var refreshed = false
        var lifted = false
    }

    private var optedIn = false
    private var failure: String? = null
    private var resumed = false
    private var menu = false
    private var touching = false
    private var observer: ViewTreeObserver? = null
    private var frame: Frame? = null
    private var armedGeometry: Geometry? = null
    private var edge: FastInkEdge? = null
    private var contact: Contact? = null
    private var replayPending = false
    private var epoch = 0L
    private var opens = 0L
    private var canceledFrames = 0L
    private var begins = 0L
    private var lists = 0L
    private var ends = 0L
    private var refreshes = 0L
    private var fed = 0L
    private var handled = 0L
    private var tips = 0L
    private var androidLifts = 0L
    private var previewLifts = 0L
    private var initialGeometry: Geometry? = null
    private val watch = ViewTreeObserver.OnPreDrawListener { reconcile(); true }
    private val settle = Runnable { contact?.takeIf { it.lifted }?.let { finishLift(it, timedOut = true) } }

    override val shieldsDraft get() = contact != null
    override val strokeLimit get() = contact?.priorStrokes ?: Int.MAX_VALUE

    override fun addOption(menu: Menu) {
        menu.add(if (failure == null) R.string.fast_ink_trial else R.string.fast_ink_fallback).apply {
            isCheckable = true
            isChecked = optedIn
            isEnabled = failure == null && sheet.page.document != null
            setOnMenuItemClickListener {
                optedIn = !optedIn
                if (!optedIn) interrupt()
                sheet.invalidate()
                true
            }
        }
    }

    override fun resumed(value: Boolean) {
        resumed = value
        if (!value) interrupt() else if (optedIn) sheet.invalidate()
    }

    override fun attached(value: Boolean) {
        if (value) {
            observer = sheet.viewTreeObserver.also { it.addOnPreDrawListener(watch) }
        } else {
            interrupt()
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(watch)
            observer = null
        }
    }

    override fun menuVisible(value: Boolean) {
        menu = value
        if (value) {
            interrupt()
            sheet.page.cancelGesture()
        } else if (optedIn) sheet.invalidate()
    }

    override fun interrupt() {
        touching = false
        retire()
    }

    private fun geometry(): Geometry? {
        if (!optedIn || !resumed || menu || failure != null || !sheet.isAttachedToWindow ||
            !sheet.isShown || sheet.windowVisibility != View.VISIBLE || !sheet.hasWindowFocus() ||
            !sheet.isLaidOut || sheet.isLayoutRequested || sheet.width <= 0 || sheet.height <= 0 ||
            sheet.page.document == null || sheet.page.eraseWithNib) return null
        val visible = Rect()
        if (!sheet.getLocalVisibleRect(visible) || visible != Rect(0, 0, sheet.width, sheet.height)) return null
        val location = IntArray(2)
        sheet.getLocationOnScreen(location)
        return Geometry(location[0], location[1], sheet.width, sheet.height, (4 * sheet.page.camera.scale).toFloat())
    }

    private fun reconcile() {
        val geometry = geometry()
        if (frame?.let { it.geometry != geometry } == true ||
            armedGeometry?.let { it != geometry } == true) retire()
        if (geometry == null || frame != null || edge != null || touching) return
        if (!sheet.isHardwareAccelerated) { strike("no-hardware-frame"); return }
        val tree = sheet.viewTreeObserver
        val callback = object : Runnable {
            override fun run() {
                // Android may already have queued this callback when unregister is called.
                if (frame?.callback !== this) return
                frame = null
                if (geometry == geometry() && !touching && tree === sheet.viewTreeObserver && tree.isAlive) {
                    arm(geometry)
                } else if (optedIn) sheet.invalidate()
            }
        }
        frame = Frame(tree, callback, geometry)
        tree.registerFrameCommitCallback(callback)
    }

    private fun arm(geometry: Geometry) {
        val token = ++epoch
        initialGeometry = initialGeometry ?: geometry
        vendor("arm") {
            val connection = fastInkEdge()
            if (connection == null) { strike("unsupported-device"); return@vendor }
            edge = connection
            armedGeometry = geometry
            connection.open(sheet, Rect(0, 0, geometry.width, geometry.height), geometry.penWidth) { signal ->
                if (Looper.myLooper() == Looper.getMainLooper()) receive(token, signal)
                else sheet.post { receive(token, signal) }
            }
            if (edge === connection) {
                opens++
                Log.i(TAG, "frame-committed arm epoch=$token host=$geometry mask=3 listener=false")
            }
        }
    }

    private fun receive(token: Long, signal: FastInkSignal) {
        if (token != epoch || edge == null) return
        val current = contact
        when (signal) {
            FastInkSignal.BEGIN -> { begins++; current?.began = true }
            FastInkSignal.LIST -> lists++
            FastInkSignal.END -> { ends++; if (current?.began == true) current.ended = true }
            FastInkSignal.REFRESH -> { refreshes++; if (current?.ended == true) current.refreshed = true }
            FastInkSignal.ERASE -> { strike("sdk-eraser"); return }
        }
        if (current?.lifted == true && current.refreshed) finishLift(current, timedOut = false)
    }

    override fun touch(event: MotionEvent): Boolean {
        if (!optedIn) return sheet.page.touch(event)
        val action = event.actionMasked
        val down = action == MotionEvent.ACTION_DOWN
        val up = action == MotionEvent.ACTION_UP
        val cancel = action == MotionEvent.ACTION_CANCEL
        if (down) touching = true
        val normalTip = event.pointerCount == 1 && event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS &&
            event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY == 0 && !sheet.page.eraseWithNib &&
            event.x >= 0 && event.x < sheet.width && event.y >= 0 && event.y < sheet.height
        if (down && normalTip) tips++
        if (cancel || !normalTip || (down && armedGeometry?.let { it != geometry() } == true) ||
            (down && (contact != null || replayPending))) {
            // Recontact before the old lift settles uses Android from DOWN. Retiring the
            // whole epoch also prevents a late old refresh from settling a new contact.
            retire()
        }
        if (down) {
            cancelFrame()
            if (normalTip && edge != null) sheet.page.document?.let { contact = Contact(it.strokeCount) }
        }
        if (contact?.lifted == false && edge != null) vendor("feed") {
            fed++
            if (edge?.feed(event) == true) handled++
        }
        val before = sheet.page.document?.strokeCount
        val consumed = sheet.page.touch(event)
        if (up && before != null && sheet.page.document?.strokeCount == before + 1) androidLifts++
        if (up || cancel) {
            touching = false
            val current = contact
            if (up && current != null && sheet.page.document?.strokeCount == current.priorStrokes + 1) {
                current.lifted = true
                previewLifts++
                if (current.refreshed) finishLift(current, timedOut = false)
                else sheet.postDelayed(settle, 120L) // Draw's lift watchdog, not a startup delay.
            } else {
                if (current != null) retire() // canceled or refused edit
                if (optedIn) sheet.invalidate() // e.g. re-arm at changed zoom after navigation
            }
        } else if (contact != null && !sheet.page.hasPenContact) {
            retire() // malformed Android sample: no partial edit and no orphan preview
        }
        return consumed
    }

    private fun finishLift(current: Contact, timedOut: Boolean) {
        if (current !== contact) return
        if (!current.ended) { strike("no-sdk-drawing-at-lift"); return }
        contact = null
        sheet.removeCallbacks(settle)
        replayPending = true
        vendor("repaint") { edge?.repaint(sheet) }
        // No refresh arrived: do not leave a live callback epoch behind for rapid recontact.
        if (timedOut) retire()
        sheet.invalidate()
    }

    override fun replayDrawn() {
        if (!shieldsDraft) replayPending = false
    }

    private fun cancelFrame() {
        val pending = frame ?: return
        frame = null
        canceledFrames++
        if (pending.observer.isAlive) pending.observer.unregisterFrameCommitCallback(pending.callback)
    }

    private fun retire() {
        cancelFrame()
        sheet.removeCallbacks(settle)
        val hadContact = contact != null
        contact = null
        val old = edge
        edge = null
        armedGeometry = null
        if (old != null) {
            ++epoch // Invalidate callback identity before any SDK cleanup call.
            vendor("close") { old.close() }
        }
        if (old != null || hadContact) sheet.invalidate()
    }

    private inline fun vendor(operation: String, action: () -> Unit) {
        try { action() }
        catch (e: Exception) { strike("$operation-${e.javaClass.simpleName}") }
        catch (e: LinkageError) { strike("$operation-${e.javaClass.simpleName}") }
    }

    private fun strike(reason: String) {
        if (failure != null) return
        failure = reason
        optedIn = false
        retire()
        Log.i(TAG, diagnostics())
        Toast.makeText(sheet.context, R.string.fast_ink_fallback, Toast.LENGTH_SHORT).show()
    }

    override fun diagnostics() = "sf-fast-ink optedIn=$optedIn armed=${edge != null} failure=${failure ?: "none"} " +
        "epoch=$epoch initialHost=$initialGeometry arms=$opens pendingFrame=${frame != null} canceledFrames=$canceledFrames " +
        "androidTip=$tips fed=$fed handled=$handled sdkBegin=$begins sdkList=$lists sdkEnd=$ends " +
        "sdkRefresh=$refreshes previewLifts=$previewLifts androidTipLifts=$androidLifts finalOwner=android"

    private companion object { const val TAG = "SketchfieldFastInk" }
}
