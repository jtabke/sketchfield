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
    private var recontact = false

    fun committed() { pending = true; ready = false; recontact = false }
    fun androidDown() { recontact = pending } // only a NEW contact after an SDK END can hold its post
    fun androidUp() { recontact = false }
    fun refreshOrTimeout() { ready = pending }
    fun takeIfIdle(sdkDown: Boolean): Boolean {
        if (!ready || recontact || sdkDown) return false
        reset()
        return true
    }
    fun reset() { pending = false; ready = false; recontact = false }
}
