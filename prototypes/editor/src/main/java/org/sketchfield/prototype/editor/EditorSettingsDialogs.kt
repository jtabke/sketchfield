package org.sketchfield.prototype.editor

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.sketchfield.core.canvas.CanvasScale
import org.sketchfield.core.canvas.PaperTone
import org.sketchfield.core.persistence.StampLibrary

/** Unified E Ink Settings sheet, in-app Gestures & Shortcuts cheatsheet, and Save Stamp prompt. */
internal object EditorSettingsDialogs {

    data class SettingsState(
        val paperTone: PaperTone,
        val canvasScale: CanvasScale,
        val railOnRight: Boolean,
        val calligraphyNib: Boolean,
        val angleSnap: Boolean,
        val gridSnap: Boolean,
        val rotationLocked: Boolean,
        val stylusButton: EditorPage.StylusButtonAction,
    )

    interface SettingsCallbacks {
        fun onPaperTone(tone: PaperTone)
        fun onCanvasScale(scale: CanvasScale)
        fun onRailOnRight(onRight: Boolean)
        fun onCalligraphyNib(enabled: Boolean)
        fun onAngleSnap(enabled: Boolean)
        fun onGridSnap(enabled: Boolean)
        fun onRotationLocked(locked: Boolean)
        fun onStylusButton(action: EditorPage.StylusButtonAction)
        fun onOpenGesturesGuide()
    }

    fun showSettings(
        context: Context,
        initial: SettingsState,
        onMenuVisibility: (Boolean) -> Unit,
        cb: SettingsCallbacks,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        val muted = context.getColor(R.color.editor_disabled)
        val tint = ColorStateList.valueOf(ink)
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var dlgRef: android.app.Dialog? = null

        fun heading(res: Int) {
            container.addView(TextView(context).apply {
                setText(res)
                textSize = 12f
                setTextColor(muted)
                paint.isFakeBoldText = true
                setPadding(0, context.dp(10), 0, context.dp(5))
            }, LinearLayout.LayoutParams(-1, -2))
        }

        // 1. Paper surface tone (Pure White / Warm Cream / Cool Gray / Dark Slate)
        heading(R.string.settings_paper_tone)
        var chosenTone = initial.paperTone
        val tones = listOf(
            PaperTone.WHITE to R.string.tone_white,
            PaperTone.WARM_CREAM to R.string.tone_cream,
            PaperTone.COOL_GRAY to R.string.tone_cool_gray,
            PaperTone.DARK_SLATE to R.string.tone_dark_slate,
        )
        val toneButtons = ArrayList<TextView>(tones.size)
        fun refreshTones() {
            tones.forEachIndexed { i, (t, _) ->
                toneButtons[i].isSelected = t == chosenTone
                toneButtons[i].isActivated = t == chosenTone
            }
        }
        val toneRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        tones.forEachIndexed { idx, (tone, labelRes) ->
            val btn = TextView(context).apply {
                setText(labelRes)
                setBackgroundResource(R.drawable.editor_pill_background)
                setTextColor(ink)
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(context.dp(4), context.dp(7), context.dp(4), context.dp(7))
                setOnClickListener {
                    chosenTone = tone
                    refreshTones()
                    cb.onPaperTone(tone)
                }
            }
            toneButtons.add(btn)
            toneRow.addView(btn, LinearLayout.LayoutParams(0, context.dp(36), 1f).apply {
                if (idx < tones.lastIndex) marginEnd = context.dp(5)
            })
        }
        refreshTones()
        container.addView(toneRow, LinearLayout.LayoutParams(-1, -2))

        // 2. Calibrated drafting scale / units
        heading(R.string.settings_scale_units)
        var chosenScale = initial.canvasScale
        val scales = CanvasScale.entries
        val scaleButtons = ArrayList<TextView>(scales.size)
        fun refreshScales() {
            scales.forEachIndexed { i, s ->
                scaleButtons[i].isSelected = s == chosenScale
                scaleButtons[i].isActivated = s == chosenScale
            }
        }
        for (chunk in listOf(scales.subList(0, 3), scales.subList(3, scales.size))) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEachIndexed { idx, scale ->
                val btn = TextView(context).apply {
                    text = scale.symbol
                    setBackgroundResource(R.drawable.editor_pill_background)
                    setTextColor(ink)
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setPadding(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
                    setOnClickListener {
                        chosenScale = scale
                        refreshScales()
                        cb.onCanvasScale(scale)
                    }
                }
                scaleButtons.add(btn)
                row.addView(btn, LinearLayout.LayoutParams(0, context.dp(36), 1f).apply {
                    if (idx < chunk.lastIndex) marginEnd = context.dp(6)
                })
            }
            container.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(6) })
        }
        refreshScales()

        // 3. Stylus side button action
        heading(R.string.stylus_button_heading)
        var chosenBtn = initial.stylusButton
        val btnOpts = listOf(
            EditorPage.StylusButtonAction.ERASER to R.string.stylus_button_eraser,
            EditorPage.StylusButtonAction.PARTIAL_ERASER to R.string.stylus_button_partial,
            EditorPage.StylusButtonAction.LASSO to R.string.stylus_button_lasso,
        )
        val btnPills = ArrayList<TextView>(btnOpts.size)
        fun refreshBtns() {
            btnOpts.forEachIndexed { i, (act, _) ->
                btnPills[i].isSelected = act == chosenBtn
                btnPills[i].isActivated = act == chosenBtn
            }
        }
        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnOpts.forEachIndexed { idx, (act, labelRes) ->
            val pill = TextView(context).apply {
                setText(labelRes)
                setBackgroundResource(R.drawable.editor_pill_background)
                setTextColor(ink)
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(context.dp(4), context.dp(6), context.dp(4), context.dp(6))
                setOnClickListener {
                    chosenBtn = act
                    refreshBtns()
                    cb.onStylusButton(act)
                }
            }
            btnPills.add(pill)
            btnRow.addView(pill, LinearLayout.LayoutParams(0, context.dp(36), 1f).apply {
                if (idx < btnOpts.lastIndex) marginEnd = context.dp(6)
            })
        }
        refreshBtns()
        container.addView(btnRow, LinearLayout.LayoutParams(-1, -2))

        // 4. Toggles (Calligraphy chisel nib, Rail side, Snaps, Rotation lock)
        heading(R.string.settings_behavior)
        fun addToggle(labelRes: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
            container.addView(CheckBox(context).apply {
                setText(labelRes)
                textSize = 13.5f
                setTextColor(ink)
                buttonTintList = tint
                isChecked = checked
                minHeight = context.dp(40)
                setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        addToggle(R.string.settings_calligraphy_nib, initial.calligraphyNib, cb::onCalligraphyNib)
        addToggle(R.string.settings_rail_right, initial.railOnRight, cb::onRailOnRight)
        addToggle(R.string.view_angle_snap, initial.angleSnap, cb::onAngleSnap)
        addToggle(R.string.view_grid_snap, initial.gridSnap, cb::onGridSnap)
        addToggle(R.string.view_lock_rotation, initial.rotationLocked, cb::onRotationLocked)

        // 5. Gestures & shortcuts button
        val guideBtn = TextView(context).apply {
            setText(R.string.gestures_guide_menu)
            setBackgroundResource(R.drawable.editor_pill_background)
            setTextColor(ink)
            textSize = 13.5f
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            setOnClickListener {
                dlgRef?.dismiss()
                cb.onOpenGesturesGuide()
            }
        }
        container.addView(guideBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })

        val scroll = ScrollView(context).apply { addView(container, ViewGroup.LayoutParams(-1, -2)) }
        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.settings_title),
            contentView = scroll,
            positiveText = context.getString(android.R.string.ok),
        )
        dlgRef = dialog
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showGesturesGuide(context: Context, onMenuVisibility: (Boolean) -> Unit) {
        val ink = context.getColor(R.color.editor_ink)
        val muted = context.getColor(R.color.editor_disabled)
        val dividerColor = context.getColor(R.color.editor_divider)
        val items = listOf(
            "2-finger drag / pinch / twist" to "Pan, zoom (0.125×–16×), and rotate canvas",
            "2-finger tap · 3-finger tap" to "Undo · Redo (works in Focus mode)",
            "1-finger tap on stroke" to "Select object (tap more objects to multi-select)",
            "Re-tap active brush" to "Open Width, Presets, Smoothing, Curves, Color & Eyedropper",
            "Long-press Eraser" to "Switch Whole/Partial & adjust Eraser size",
            "Re-tap or long-press Shape" to "Pick shape, Fill closed shapes, Solid/Dashed/Dotted",
            "Tap 100% zoom badge" to "Canvas Minimap, Paper Grid, Ruler, Symmetry & Saved Views",
            "Long-press 100% badge" to "Overview (fit entire drawing)",
            "Long-press quick color / preset" to "Pin current color or brush settings to that slot",
            "Ruler & Symmetry pills" to "Drag/twist to position · tap × pill to close",
            "Keyboard shortcuts" to "Ctrl+Z/Y · 1–5 brushes · E/L/S/T/R/F/0 · Esc",
        )
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        items.forEachIndexed { idx, (gesture, action) ->
            container.addView(TextView(context).apply {
                text = gesture
                textSize = 13f
                setTextColor(ink)
                paint.isFakeBoldText = true
                setPadding(0, context.dp(6), 0, context.dp(1))
            }, LinearLayout.LayoutParams(-1, -2))
            container.addView(TextView(context).apply {
                text = action
                textSize = 12.5f
                setTextColor(muted)
                setPadding(0, 0, 0, context.dp(6))
            }, LinearLayout.LayoutParams(-1, -2))
            if (idx < items.lastIndex) {
                container.addView(View(context).apply { setBackgroundColor(dividerColor) },
                    LinearLayout.LayoutParams(-1, context.dp(1).coerceAtLeast(1)))
            }
        }
        val scroll = ScrollView(context).apply { addView(container, ViewGroup.LayoutParams(-1, -2)) }
        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.gestures_guide_title),
            contentView = scroll,
            positiveText = context.getString(android.R.string.ok),
        )
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showSaveStamp(
        context: Context,
        onMenuVisibility: (Boolean) -> Unit,
        onSave: (String) -> Unit,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        val input = EditText(context).apply {
            hint = context.getString(R.string.stamps_name_hint)
            setTextColor(ink)
            setHintTextColor(context.getColor(R.color.editor_disabled))
            textSize = 15f
            isSingleLine = true
            setBackgroundResource(R.drawable.eink_input_background)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        onMenuVisibility(true)
        var dlgRef: android.app.Dialog? = null
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.stamps_save_title),
            contentView = input,
            positiveText = context.getString(R.string.save_view_action),
            dismissOnPositive = false,
            onPositive = {
                val valid = StampLibrary.validName(input.text.toString())
                if (valid == null) {
                    input.error = context.getString(R.string.stamps_name_required)
                } else {
                    dlgRef?.dismiss()
                    onSave(valid)
                }
            },
            negativeText = context.getString(android.R.string.cancel),
        )
        dlgRef = dialog
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }
}
