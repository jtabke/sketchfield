package org.sketchfield.app

import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.platform.android.NoOpFastInkBridge

internal fun createFastInkBridge(): FastInkBridge = NoOpFastInkBridge()
