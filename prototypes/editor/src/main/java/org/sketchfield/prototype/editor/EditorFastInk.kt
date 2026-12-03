package org.sketchfield.prototype.editor

import android.view.MotionEvent

/** Optional display owner. Android input and document edits stay in EditorPage. */
internal interface EditorFastInk {
    val active: Boolean
    val androidOnly: Boolean
    fun resumed(value: Boolean)
    fun attached(value: Boolean)
    fun menuVisible(value: Boolean)
    fun interrupt()
    fun sceneChanged()
    fun geometryChanged()
    fun touch(event: MotionEvent): Boolean
    fun diagnostics(): String
}
