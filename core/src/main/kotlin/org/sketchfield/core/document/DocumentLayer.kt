package org.sketchfield.core.document

/** Layers are ordered from bottom to top; stroke IDs remain unique across the whole document. */
data class DocumentLayer(val id: Long, val name: String, val visible: Boolean = true, val locked: Boolean = false) {
    init { require(id > 0 && validName(name) == name) }

    companion object {
        const val BASE_ID = 1L
        const val LIMIT = 32
        const val NAME_LIMIT = 32
        val DEFAULT = listOf(DocumentLayer(BASE_ID, "Layer 1"))

        fun validName(input: String): String? = input.trim().takeIf {
            it.isNotEmpty() && it.length <= NAME_LIMIT && it.none { c ->
                c.isISOControl() || c == '\u2028' || c == '\u2029'
            } && Charsets.UTF_8.newEncoder().canEncode(it)
        }
    }
}
