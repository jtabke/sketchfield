package org.sketchfield.prototype.editor

import android.view.Menu
import android.view.MotionEvent

/** The generic APK has no trial instance, UI or vendor dependency. */
internal interface EditorFastInk {
    val shieldsDraft: Boolean
    val strokeLimit: Int
    fun addOption(menu: Menu)
    fun resumed(value: Boolean)
    fun attached(value: Boolean)
    fun menuVisible(value: Boolean)
    fun interrupt()
    fun touch(event: MotionEvent): Boolean
    fun replayDrawn()
    fun diagnostics(): String
}
