package org.sketchfield.v2

import kotlin.math.abs
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.BlendKind
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusCalibration
import org.sketchfield.v2.ink.StylusProfile

/**
 * Automated guardrails preventing live-vs-rerender drift, low-end pressure dropouts,
 * top-end clipping, and rotated-viewport tile-culling regressions BEFORE any APK reaches hardware.
 */
class BrushParityGuardTest {

    @Test fun allPressureCurvesStayContinuousWithWideDynamicRange() {
        val sampleForces = floatArrayOf(0.01f, 0.05f, 0.15f, 0.30f, 0.50f, 0.70f, 0.85f, 0.95f, 1.00f)
        val profiles = listOf(
            StylusProfile.DEFAULT,
            StylusProfile(minForce = 0.005f, midForce = 0.12f, maxForce = 0.55f), // light hand
            StylusProfile(minForce = 0.015f, midForce = 0.32f, maxForce = 0.90f), // heavy hand
        )
        for (profile in profiles) {
            for (feel in PressureFeel.entries) {
                var prev = 0f
                for (raw in sampleForces) {
                    val cal = feel.calibrate(raw, profile)
                    assertTrue("Expected $feel($raw) > $prev, got $cal", cal > prev)
                    prev = cal
                }
                val feather = feel.calibrate(0.01f, profile)
                assertTrue("Feather touch dropped too low for $feel: $feather", feather >= 0.02f)
                val spread = feel.calibrate(0.60f, profile) - feel.calibrate(0.03f, profile)
                assertTrue("Dynamic spread too narrow for $feel/$profile: $spread", spread >= 0.40f)
            }
        }
    }

    @Test fun booxLiveTintMatchesRerenderedDensityForAllBrushes() {
        // PENCIL uses BOOX STROKE_STYLE_CHARCOAL_V2 directly (no white tint) for authentic charcoal live ink.
        assertEquals(0f, ProductBrush.PENCIL.profile.booxLiveTintWhite, 1e-5f)
        val lightMean = StylusCalibration.expectedPencilGrainMean(band = 0)
        val normalMean = StylusCalibration.expectedPencilGrainMean(band = 1)
        val medMean = StylusCalibration.expectedPencilGrainMean(band = 2)
        val firmMean = StylusCalibration.expectedPencilGrainMean(band = 3)
        assertTrue("Light Pencil grain mean should be 0.42..0.52, got $lightMean", lightMean in 0.42f..0.52f)
        assertTrue("Firm Pencil grain mean should be 0.72..0.82, got $firmMean", firmMean in 0.72f..0.82f)
        assertTrue("Pencil grain floors must stay > 0 so thin lines stay continuous", StylusCalibration.PENCIL_GRAIN_FLOORS.all { it >= 15 })
        assertTrue("Pencil grain mean must increase with pressure", lightMean < normalMean && normalMean < medMean && medMean < firmMean)

        for (brush in ProductBrush.entries) {
            if (brush == ProductBrush.PENCIL) continue
            val booxEffectiveDensity = 1f - brush.profile.booxLiveTintWhite
            val rerenderDensity = when (brush.profile.blendKind) {
                BlendKind.OPAQUE, BlendKind.CHISEL_NIB -> 1.0f
                BlendKind.GRAPHITE_GRAIN -> StylusCalibration.expectedPencilGrainMean(band = 1)
                BlendKind.MULTIPLY_BUILDUP -> StylusCalibration.MARKER_ALPHA / 255f
            }
            val diff = abs(booxEffectiveDensity - rerenderDensity)
            assertTrue(
                "Tone mismatch on ${brush.displayName}: BOOX live=$booxEffectiveDensity vs rerender=$rerenderDensity (diff=$diff)",
                diff <= 0.06f,
            )
        }
    }

    @Test fun booxLiveWidthsMatchRerenderedWidthsWithoutLowEndDrop() {
        // Empirical BOOX Note Air 3 C TouchHelper response fractions across raw Wacom force.
        fun booxFountainFrac(raw: Float): Float = (0.16 + 0.84 * raw.toDouble().pow(0.85)).toFloat()
        fun booxNeoBrushFrac(raw: Float): Float = 0.10f + 0.90f * raw
        // BOOX STROKE_STYLE_CHARCOAL (V1) has no +3px floor (~0.9x nominal width across pressure).
        fun booxCharcoalFrac(raw: Float): Float = (0.35 + 0.60 * raw.toDouble().pow(0.45)).toFloat()
        fun booxSquarePenFrac(raw: Float): Float = (0.24 + 0.76 * raw.toDouble().pow(0.55)).toFloat()

        // BRUSH must be clearly distinct from CONTOUR in expressive width range.
        assertTrue(
            "BRUSH maxWidth (${ProductBrush.BRUSH.maxWidth}) must be clearly wider than CONTOUR (${ProductBrush.CONTOUR.maxWidth})",
            ProductBrush.BRUSH.maxWidth >= ProductBrush.CONTOUR.maxWidth * 2.5f,
        )

        for (brush in ProductBrush.entries) {
            if (!brush.supportsHardwareRawInk(PaletteColor.BLACK)) continue
            val p = brush.profile
            val booxNominalPx = p.maxWidth * p.booxLiveWidthMult
            if (brush.pressureSensitive) {
                val minFloor = when (brush) {
                    ProductBrush.PENCIL -> 0.5f
                    ProductBrush.CHISEL -> 3.0f
                    else -> 5.0f
                }
                assertTrue(
                    "${brush.displayName} BOOX live floor too small (< $minFloor px) — risks low-end skips",
                    p.booxLiveMinPx >= minFloor,
                )
                for (raw in floatArrayOf(0.20f, 0.55f)) {
                    val cal = PressureFeel.BALANCED.calibrate(raw)
                    val rerenderW = brush.widthAt(cal)
                    val liveFrac = when (brush) {
                        ProductBrush.PENCIL -> booxCharcoalFrac(raw)
                        ProductBrush.CHISEL -> booxSquarePenFrac(raw)
                        ProductBrush.BRUSH -> booxNeoBrushFrac(raw)
                        else -> booxFountainFrac(raw)
                    }
                    val booxLiveW = booxNominalPx * liveFrac
                    val relDiff = abs(rerenderW - booxLiveW) / rerenderW.coerceAtLeast(1f)
                    assertTrue(
                        "Width mismatch on ${brush.displayName} at raw=$raw: live=${"%.2f".format(booxLiveW)}px vs rerender=${"%.2f".format(rerenderW)}px (${(relDiff * 100).toInt()}%)",
                        relDiff <= 0.22f,
                    )
                }
            } else {
                // Constant-width brushes (Fineliner) must match 1:1.
                assertEquals(brush.widthAt(0.5f), booxNominalPx, 0.05f)
            }
        }
    }

    @Test fun rotatedViewportProjectionStaysTightAndDocumentDamageIsLocalized() {
        val cam = Camera(left = 500.0, top = 500.0, scale = 1.0, angleRad = Math.toRadians(37.0))
        val l = 400.0; val t = 400.0; val r = 460.0; val b = 460.0
        val x0 = cam.worldX(l, t); val y0 = cam.worldY(l, t)
        val x1 = cam.worldX(r, t); val y1 = cam.worldY(r, t)
        val x2 = cam.worldX(l, b); val y2 = cam.worldY(l, b)
        val x3 = cam.worldX(r, b); val y3 = cam.worldY(r, b)
        val clipWorld = WorldBounds(
            minOf(x0, x1, x2, x3), minOf(y0, y1, y2, y3),
            maxOf(x0, x1, x2, x3), maxOf(y0, y1, y2, y3),
        )
        assertTrue("Expected tight rotated projection (< 100w), got ${clipWorld.width}", clipWorld.width < 100.0)
        assertTrue("Expected tight rotated projection (< 100h), got ${clipWorld.height}", clipWorld.height < 100.0)

        val doc = SceneDocument()
        val added = doc.addStroke(
            ProductBrush.PENCIL, PaletteColor.GRAY_DARK, 1f,
            PackedSamples.from(listOf(InputPoint(10.0, 10.0, 1L, 0.3f), InputPoint(80.0, 20.0, 8L, 0.5f))),
        )
        assertTrue(added != null && doc.lastDamageBounds != null)
        assertTrue(doc.lastDamageBounds!!.width < 200.0)
    }

    @Test fun holdToSnapRecognizesLinesAndCirclesOnlyWhenHeldStill() {
        // Fast freehand line (120 ms total, no end hold) must NOT snap.
        val fastLine = PackedSamples.from((0..12).map { i ->
            InputPoint(100.0 + i * 20.0, 200.0 + (if (i % 2 == 0) 2.0 else -2.0), i * 10L, 0.5f)
        })
        assertTrue(org.sketchfield.v2.tools.ShapeRecognizer.recognizeHoldSnap(fastLine, 1.0) == null)

        // Held straight line (pauses 450 ms at endpoint) snaps cleanly to 2 endpoints.
        val heldLine = PackedSamples.from(
            (0..12).map { i -> InputPoint(100.0 + i * 20.0, 200.0 + (if (i % 2 == 0) 2.5 else -2.5), i * 12L, 0.5f) } +
                listOf(InputPoint(341.0, 201.0, 620L, 0.5f)),
        )
        val snappedLine = org.sketchfield.v2.tools.ShapeRecognizer.recognizeHoldSnap(heldLine, 1.0)
        assertTrue("Expected held line to snap", snappedLine != null && snappedLine.size == 2)

        // Held closed circle snaps to smooth fitted ellipse.
        val circlePts = (0..36).map { i ->
            val a = 2.0 * Math.PI * i / 36.0
            InputPoint(400.0 + kotlin.math.cos(a) * 90.0, 400.0 + kotlin.math.sin(a) * 90.0, i * 12L, 0.5f)
        } + listOf(InputPoint(490.0, 401.0, 920L, 0.5f))
        val snappedCircle = org.sketchfield.v2.tools.ShapeRecognizer.recognizeHoldSnap(PackedSamples.from(circlePts), 1.0)
        assertTrue("Expected held circle to snap", snappedCircle != null && snappedCircle.size >= 16)
    }

    @Test fun constantScreenBrushSizeHoldsExactAcrossFullZoomRange() {
        val zooms = doubleArrayOf(0.10, 0.50, 1.0, 4.0, 12.0)
        val screenScales = floatArrayOf(0.5f, 1.0f, 3.8f)
        for (brush in ProductBrush.entries) {
            for (screenScale in screenScales) {
                val expectedScreenW = brush.widthAt(0.6f, screenScale)
                for (zoom in zooms) {
                    val worldScale = ProductBrush.worldScaleForZoom(screenScale, zoom)
                    val renderedScreenW = (brush.widthAt(0.6f, worldScale) * zoom).toFloat()
                    assertEquals(
                        "Screen width drifted for ${brush.displayName} at scale=$screenScale zoom=$zoom",
                        expectedScreenW,
                        renderedScreenW,
                        0.02f,
                    )
                }
            }
        }
    }

    @Test fun kaleido3PaletteNeverCrossesHardwareRawInkOctantOnPencilTint() {
        fun octant(r: Int, g: Int, b: Int): Int =
            (if (r >= 128) 4 else 0) or (if (g >= 128) 2 else 0) or (if (b >= 128) 1 else 0)

        val tint = ProductBrush.PENCIL.profile.booxLiveTintWhite
        for (color in PaletteColor.entries) {
            val r = (color.rgb ushr 16) and 0xFF
            val g = (color.rgb ushr 8) and 0xFF
            val b = color.rgb and 0xFF
            val lr = (r + (255 - r) * tint).toInt().coerceIn(0, 255)
            val lg = (g + (255 - g) * tint).toInt().coerceIn(0, 255)
            val lb = (b + (255 - b) * tint).toInt().coerceIn(0, 255)
            assertEquals(
                "Kaleido 3 raw-ink hue flip risk on ${color.label}: base=($r,$g,$b) vs pencilLive=($lr,$lg,$lb)",
                octant(r, g, b),
                octant(lr, lg, lb),
            )
        }
        // The 6 left-rail accent colors must span all 6 distinct Kaleido 3 RGB/CMY octants.
        val railAccents = PaletteColor.quickDefaults.drop(4)
        assertEquals(6, railAccents.size)
        val railOctants = railAccents.map { c ->
            octant((c.rgb ushr 16) and 0xFF, (c.rgb ushr 8) and 0xFF, c.rgb and 0xFF)
        }.toSet()
        assertEquals("Left-rail accents must occupy 6 distinct Kaleido 3 octants", 6, railOctants.size)
    }

    @Test fun allBrushSizeRangesAndPresetsMatchPhysicalCapabilities() {
        for (brush in ProductBrush.entries) {
            val p = brush.profile
            assertTrue("${brush.displayName} minScale (${p.minScale}) must be < maxScale (${p.maxScale})", p.minScale < p.maxScale)
            assertTrue("${brush.displayName} defaultScale must be within [minScale, maxScale]", brush.defaultScale in p.minScale..p.maxScale)
            assertEquals("${brush.displayName} must expose 4 calibrated size presets", 4, p.sizePresets.size)
            for (i in p.sizePresets.indices) {
                val s = p.sizePresets[i]
                assertTrue("${brush.displayName} preset[$i]=$s outside [${p.minScale}, ${p.maxScale}]", s in p.minScale..p.maxScale)
                if (i > 0) {
                    assertTrue("${brush.displayName} presets must be strictly increasing", s > p.sizePresets[i - 1])
                }
            }
            assertEquals(0, brush.sizeBucket(p.minScale))
            assertEquals(3, brush.sizeBucket(p.maxScale))
        }
        // Pencil displayWidthPx honestly reflects BOOX NeoCharcoalPen's ~5px physical floor.
        val minPencilDisplayPx = ProductBrush.PENCIL.displayWidthPx(ProductBrush.PENCIL.profile.minScale)
        assertTrue("Pencil minimum display width ($minPencilDisplayPx px) should honestly reflect NeoCharcoalPen floor (>= 5.0px)", minPencilDisplayPx >= 5.0f)
        // Fineliner reaches crisp ~1.2px technical hairlines at its minimum stop.
        val minFinelinerPx = ProductBrush.FINELINER.displayWidthPx(ProductBrush.FINELINER.profile.minScale)
        assertTrue("Fineliner minimum width ($minFinelinerPx px) should reach crisp <= 1.3px hairlines", minFinelinerPx <= 1.3f)
    }
}
