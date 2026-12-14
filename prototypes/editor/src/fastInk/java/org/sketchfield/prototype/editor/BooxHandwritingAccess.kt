package org.sketchfield.prototype.editor

import android.view.View
import com.onyx.android.sdk.api.device.epd.UpdateMode
import org.lsposed.hiddenapibypass.HiddenApiBypass

/** Private debug build only. Resolve these before SDMDevice caches its reflective lookups. */
internal object BooxHandwritingAccess {
    private const val HELPER = "android.onyx.ViewUpdateHelper"
    private const val OWNER = "Landroid/onyx/ViewUpdateHelper;->"

    // Exact signatures read by onyxsdk-device 1.3.7 for the EpdPenManager sequence.
    // Notable enables every hidden API; this build does not.
    private val methods = listOf(
        "setScreenHandWritingPenState(I)V",
        "setStrokeStyle(I)V",
        "setStrokeColor(I)V",
        "setStrokeWidth(F)V",
        "moveTo(Landroid/view/View;FFFF)V",
        "quadTo(Landroid/view/View;FFIF)V",
        "penUp()V",
    )
    private val modes = listOf("UI_DU_MODE", "HAND_WRITING_REPAINT_MODE")

    // A missing regional method must not disable fast drawing or the full-sheet fallback.
    val supportsRegionalRepaint: Boolean by lazy {
        unavailable == null && listOf("invalidate", "invalidateWithUpdateMode").any { name ->
            try {
                val method = View::class.java.getMethod(name, *Array(5) { Int::class.javaPrimitiveType!! })
                method.returnType == Void.TYPE
            } catch (_: NoSuchMethodException) { false }
        }
    }

    /** Fastest view/transient waveform available for two-finger pan/zoom; falls back to DU. */
    val fastNavigationMode: UpdateMode by lazy {
        if (unavailable != null) UpdateMode.DU
        else try {
            val helper = Class.forName(HELPER, false, View::class.java.classLoader)
            when {
                runCatching { helper.getField("UI_X_A2_MODE").getInt(null) != 0 }.getOrDefault(false) -> UpdateMode.ANIMATION_X
                runCatching { helper.getField("UI_A2_QUALITY_MODE").getInt(null) != 0 }.getOrDefault(false) -> UpdateMode.ANIMATION_QUALITY
                else -> UpdateMode.DU
            }
        } catch (_: Exception) {
            UpdateMode.DU
        }
    }

    /** Null means the required symbols resolve, not that ink is visible on the panel. */
    val unavailable: String? by lazy {
        val helper = try { Class.forName(HELPER, false, View::class.java.classLoader) }
        catch (_: ClassNotFoundException) { return@lazy "no-boox-view-update-helper" }

        val allowed = methods.map { OWNER + it } + modes.map { "$OWNER$it:I" } + listOf(
            "Landroid/view/View;->invalidate(I)V",
            "Landroid/view/View;->invalidateWithUpdateMode(I)V",
            "Landroid/view/View;->invalidate(IIIII)V",
            "Landroid/view/View;->invalidateWithUpdateMode(IIIII)V",
            // Optional fast-navigation view/transient update symbols (return-type-agnostic prefixes).
            "${OWNER}applyTransientUpdate",
            "${OWNER}clearTransientUpdate",
            "${OWNER}UI_A2_QUALITY_MODE:I",
            "${OWNER}UI_X_A2_MODE:I",
            "${OWNER}UI_MONO_A2_MODE:I",
            "${OWNER}UI_GC_MODE:I",
            "Landroid/view/View;->enableA2",
            "Landroid/view/View;->disableA2",
            "Landroid/view/View;->setDefaultUpdateMode",
            "Landroid/view/View;->resetUpdateMode",
        )
        if (!HiddenApiBypass.addHiddenApiExemptions(*allowed.toTypedArray())) {
            return@lazy "handwriting-access-denied"
        }

        // The SDK can silently ignore a missing method. Verify the actual firmware signatures
        // before handing it live ink; the normal Android replay remains available either way.
        for (signature in methods) {
            val name = signature.substringBefore('(')
            val type = java.lang.invoke.MethodType.fromMethodDescriptorString(
                signature.substring(name.length), View::class.java.classLoader,
            )
            val method = try { helper.getMethod(name, *type.parameterArray()) }
            catch (_: NoSuchMethodException) { return@lazy "missing-$name" }
            if (method.returnType != type.returnType() ||
                !java.lang.reflect.Modifier.isStatic(method.modifiers)) return@lazy "unexpected-$name"
        }
        for (mode in modes) {
            val field = try { helper.getField(mode) }
            catch (_: NoSuchFieldException) { return@lazy "missing-$mode" }
            if (field.type != Int::class.javaPrimitiveType ||
                !java.lang.reflect.Modifier.isStatic(field.modifiers)) return@lazy "unexpected-$mode"
        }
        null
    }
}
