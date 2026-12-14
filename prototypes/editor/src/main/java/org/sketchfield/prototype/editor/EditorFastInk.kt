package org.sketchfield.prototype.editor

import android.view.MotionEvent
import org.sketchfield.core.ink.InkBounds

/** Optional display owner. Android input and document edits stay in EditorPage. */
internal interface EditorFastInk {
    val active: Boolean
    val androidOnly: Boolean
    fun resumed(value: Boolean)
    fun attached(value: Boolean)
    fun menuVisible(value: Boolean)
    fun windowFocusRestored()
    fun interrupt()
    fun releaseForShape() = interrupt()
    fun navigating(active: Boolean, overlay: android.view.View? = null) = Unit
    fun onNavigationFrame(overlay: android.view.View) = Unit
    fun fullRefresh() = Unit
    fun sceneChanged(bounds: InkBounds? = null)
    fun geometryChanged()
    fun touch(event: MotionEvent): Boolean
    fun hover(event: MotionEvent) = Unit
    fun diagnostics(): String
    fun timingDiagnostics(): String? = null
}
