package org.sketchfield.app

import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.platform.android.NativePencilRegistry
import org.sketchfield.platform.boox.BooxCharcoalRenderer
import org.sketchfield.platform.boox.BooxTouchHelperBridge

internal fun createFastInkBridge(): FastInkBridge {
    if (NativePencilRegistry.renderer == null) {
        NativePencilRegistry.renderer = BooxCharcoalRenderer()
    }
    return BooxTouchHelperBridge()
}
