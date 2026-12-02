package org.sketchfield.probe

internal enum class TrialMode(val arg: String) {
    Surface("surface"), RawOff("raw-off"), RawOn("raw-on"), Reference("reference");

    val hardwarePreview get() = this == RawOn || this == Reference

    companion object {
        fun parse(arg: String?) = if (arg == null) Surface else entries.find { it.arg == arg }
    }
}

/** END commits the vector. Only the reference View waits for a pen-up repaint or its
 * one-shot timeout. Either can arrive during recontact; neither may submit twice. */
internal class ReferenceLift {
    var pending = false
        private set
    private var ready = false
    private var contactHoldsPost = false

    fun committed(recontactBeforeBegin: Boolean = false) {
        pending = true; ready = false
        // END can release its own contact without an Android UP, but not a later contact.
        if (!recontactBeforeBegin) contactHoldsPost = false
    }
    fun androidDown() { contactHoldsPost = true }
    fun androidUp() { contactHoldsPost = false }
    fun refreshOrTimeout() { ready = pending }
    fun takeIfIdle(sdkDown: Boolean): Boolean {
        if (!ready || contactHoldsPost || sdkDown) return false
        reset()
        return true
    }
    fun reset() { pending = false; ready = false; contactHoldsPost = false }
}
