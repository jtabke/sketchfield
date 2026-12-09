package org.sketchfield.probe

/** Coordinates at the input boundary are sheet pixels, not screen or world coordinates. */
internal data class Nib(val x: Float, val y: Float, val pressure: Float, val timeMs: Long)
internal const val PEN_WIDTH = 4f // world units; deliberately monoline in this trial

internal data class Pose(val left: Double, val top: Double, val scale: Double) {
    fun sample(p: Nib) = Sample(left + p.x / scale, top + p.y / scale, p.pressure, p.timeMs)
    fun x(world: Double) = ((world - left) * scale).toFloat()
    fun y(world: Double) = ((world - top) * scale).toFloat()
}

internal data class Box(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    fun include(b: Box) = Box(minOf(left, b.left), minOf(top, b.top),
        maxOf(right, b.right), maxOf(bottom, b.bottom))
    companion object {
        fun at(p: Sample) = Box(p.x, p.y, p.x, p.y)
    }
}

internal class TrialStroke(val points: List<Sample>) {
    val bounds: Box
    init {
        var left = points.first().x; var right = left
        var top = points.first().y; var bottom = top
        for (p in points) {
            left = minOf(left, p.x); right = maxOf(right, p.x)
            top = minOf(top, p.y); bottom = maxOf(bottom, p.y)
        }
        bounds = Box(left, top, right, bottom)
    }
}

internal data class SheetFrame(val pose: Pose, val strokes: List<TrialStroke>, val damage: Box?, val committed: Int)

/** One small W0 page. Vendor callbacks can arrive off the UI thread. Never retain a vendor
 * point, hold the monitor across a surface post, or schedule UI work per raw-on MOVE. */
internal class TrialInk {
    private class Draft(val pose: Pose, val first: Sample?) {
        val stream = ArrayList<Sample>()
        var authoritative: List<Sample>? = null
        var sawContactUp = false
        var afterUpBegin: Draft? = null
    }

    private val camera = Camera()
    private val finished = mutableListOf<TrialStroke>()
    private var draft: Draft? = null
    // UP then DOWN on an open draft. Until the next SDK BEGIN, that draft can still receive
    // LIST/END, but it isn't a live stroke for the new contact or part of a pending frame.
    @get:Synchronized var recontactBeforeBegin = false
        private set
    private val liveDraft get() = if (recontactBeforeBegin) null else draft
    private var epoch = 0L
    private var full = true
    private var dirty: Box? = null
    val down: Boolean @Synchronized get() = liveDraft != null
    val count: Int @Synchronized get() = finished.size
    @get:Synchronized var listCount: Int = 0
        private set
    @get:Synchronized var sampleCount: Long = 0
        private set
    val pose: Pose @Synchronized get() = Pose(camera.left, camera.top, camera.scale)

    @get:Synchronized var discardedDrafts = 0L
        private set

    @Synchronized fun discardDraft(id: Long): Boolean {
        if (id != epoch) return false
        recontactBeforeBegin = false
        if (draft == null) return false
        draft = null
        discardedDrafts++
        full = true
        return true
    }

    @Synchronized fun contactUp(id: Long) { if (id == epoch) draft?.sawContactUp = true }

    @Synchronized fun contactDown(id: Long) {
        val old = draft ?: return
        if (id != epoch || !old.sawContactUp) return
        // Without a second SDK BEGIN, even a confirmed Android recontact can precede END(A).
        val next = old.afterUpBegin
        if (next == null) recontactBeforeBegin = true
        else { discardDraft(id); draft = next }
    }

    // Old callbacks cannot commit into a new viewport, even if the SDK delivers a late END.
    @Synchronized fun newSession(): Long {
        discardDraft(epoch)
        full = true
        dirty = null
        return ++epoch
    }

    private fun damage(b: Box) { dirty = dirty?.include(b) ?: b }

    @Synchronized fun begin(id: Long, p: Nib?, preview: Boolean): Boolean {
        if (id != epoch) return false
        // Only now is an open predecessor missing its END. If END won, this just clears the flag.
        if (recontactBeforeBegin) discardDraft(id)
        val d = draft ?: Draft(pose, p?.let(pose::sample)).also { draft = it }
        // After an observed UP, this may be a repeated BEGIN or the next SDK BEGIN ahead of
        // Android DOWN. Keep its SDK suffix separately until DOWN confirms a new contact.
        if (d.sawContactUp && d.afterUpBegin == null) d.afterUpBegin = Draft(d.pose, p?.let(d.pose::sample))
        if (p != null) append(d, p, preview)
        return true
    }

    private fun append(d: Draft, p: Nib, preview: Boolean) {
        val s = d.pose.sample(p)
        d.afterUpBegin?.stream?.let { if (s != it.lastOrNull()) it.add(s) }
        val previous = d.stream.lastOrNull()
        if (s == previous) return // timestamp alone is not a duplicate test
        d.stream.add(s)
        if (preview) damage(Box.at(s).let { if (previous == null) it else it.include(Box.at(previous)) })
    }

    @Synchronized fun move(id: Long, p: Nib, preview: Boolean) {
        if (id == epoch) draft?.let { append(it, p, preview) }
    }

    @Synchronized fun list(id: Long, points: Iterable<Nib>) {
        val d = draft ?: return
        if (id != epoch) return
        val copied = points.map(d.pose::sample) // consume SDK-backed iteration before its callback returns
        if (copied.isNotEmpty()) { d.authoritative = copied; d.afterUpBegin?.authoritative = copied }
    }

    @Synchronized fun end(id: Long, p: Nib?, preview: Boolean): Boolean {
        val d = draft ?: return false
        if (id != epoch) return false
        draft = null
        if (p != null) append(d, p, preview)
        val list = d.authoritative
        // Replace the move stream with the cumulative list; preserve missing endpoints/dots.
        val points = if (list == null) d.stream else buildList {
            d.first?.takeIf { it != list.first() }?.let(::add)
            addAll(list)
            p?.let(d.pose::sample)?.takeIf { it != last() }?.let(::add)
        }
        if (points.isEmpty()) return false
        val stroke = TrialStroke(points)
        finished.add(stroke)
        if (list != null) listCount++
        sampleCount += points.size
        damage(stroke.bounds)
        // Either owner's live track may extend outside the corrected cumulative list.
        if (list != null && d.stream.isNotEmpty()) damage(TrialStroke(d.stream).bounds)
        return true
    }

    @Synchronized fun navigate(oldX: Double, oldY: Double, x: Double, y: Double, ratio: Double) {
        check(draft == null)
        camera.navigate(oldX, oldY, x, y, ratio)
        full = true
    }

    @Synchronized fun repaint() { full = true }

    /** null damage means repaint the viewport. A firmware-owned live stroke is never painted
     * twice. If recontact beats the handoff, leave damage pending until the next lift. */
    @Synchronized fun takeFrame(hardwarePreview: Boolean): SheetFrame? {
        val live = liveDraft
        if ((!full && dirty == null) || (hardwarePreview && live != null)) return null
        val strokes = finished.toMutableList()
        live?.stream?.takeIf { it.isNotEmpty() }?.let { strokes.add(TrialStroke(it.toList())) }
        return SheetFrame(pose, strokes, if (full) null else dirty, finished.size).also { full = false; dirty = null }
    }
}
