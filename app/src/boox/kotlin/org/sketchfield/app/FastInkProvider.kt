package org.sketchfield.app

import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.platform.boox.BooxTouchHelperBridge

internal fun createFastInkBridge(): FastInkBridge = BooxTouchHelperBridge()
