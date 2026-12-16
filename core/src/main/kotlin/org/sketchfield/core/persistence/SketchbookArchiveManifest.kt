package org.sketchfield.core.persistence

/**
 * Pure-Kotlin, zero-dependency manifest codec for portable Sketchfield multi-sketch archives
 * (`.zip` backups and Syncthing-friendly sync folder mirrors).
 */
object SketchbookArchiveManifest {
    const val FORMAT_VERSION = 1

    data class FolderEntry(
        val id: String,
        val title: String,
        val parentId: String?,
    )

    data class SketchEntry(
        val id: String,
        val title: String,
        val folderId: String?,
        val pinned: Boolean,
        val paperGridWire: Int,
        val modifiedAtMs: Long,
        val fileName: String,
    )

    data class Manifest(
        val version: Int = FORMAT_VERSION,
        val exportedAtMs: Long,
        val folders: List<FolderEntry>,
        val sketches: List<SketchEntry>,
    )

    /** Cross-platform filename safe across Android, Linux, macOS, Windows, and Syncthing. */
    fun safeFileStem(title: String, fallbackId: String): String {
        val cleaned = buildString {
            for (ch in title.trim()) {
                when {
                    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == ' ' -> append(ch)
                    ch == '.' -> append('_')
                    else -> append('_')
                }
            }
        }.trim().replace(Regex("\\s+"), " ").replace(Regex("[_ ]*_+[_ ]*"), "_").trim('_', ' ')
        val shortId = fallbackId.replace("-", "").take(8)
        val stem = if (cleaned.isEmpty()) "sketch" else cleaned.take(40).trimEnd('_', ' ')
        return if (shortId.isEmpty()) stem else "${stem}__${shortId}"
    }

    fun encode(manifest: Manifest): String {
        val sb = StringBuilder(512)
        sb.append("{\n")
        sb.append("  \"version\": ").append(manifest.version).append(",\n")
        sb.append("  \"exportedAtMs\": ").append(manifest.exportedAtMs).append(",\n")
        sb.append("  \"folders\": [")
        if (manifest.folders.isNotEmpty()) sb.append('\n')
        manifest.folders.forEachIndexed { idx, f ->
            sb.append("    {\"id\": ").append(quote(f.id))
            sb.append(", \"title\": ").append(quote(f.title))
            sb.append(", \"parentId\": ").append(if (f.parentId == null) "null" else quote(f.parentId))
            sb.append('}')
            if (idx < manifest.folders.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append(if (manifest.folders.isNotEmpty()) "  ],\n" else "],\n")
        sb.append("  \"sketches\": [")
        if (manifest.sketches.isNotEmpty()) sb.append('\n')
        manifest.sketches.forEachIndexed { idx, s ->
            sb.append("    {\"id\": ").append(quote(s.id))
            sb.append(", \"title\": ").append(quote(s.title))
            sb.append(", \"folderId\": ").append(if (s.folderId == null) "null" else quote(s.folderId))
            sb.append(", \"pinned\": ").append(s.pinned)
            sb.append(", \"paperGrid\": ").append(s.paperGridWire)
            sb.append(", \"modifiedAtMs\": ").append(s.modifiedAtMs)
            sb.append(", \"fileName\": ").append(quote(s.fileName))
            sb.append('}')
            if (idx < manifest.sketches.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append(if (manifest.sketches.isNotEmpty()) "  ]\n" else "]\n")
        sb.append("}\n")
        return sb.toString()
    }

    fun decode(json: String): Manifest {
        val parser = JsonReader(json)
        val root = parser.readObject()
        val version = (root["version"] as? Number)?.toInt()
            ?: throw IllegalArgumentException("Missing archive manifest version")
        if (version != FORMAT_VERSION) {
            throw IllegalArgumentException("Unsupported archive manifest version: $version")
        }
        val exportedAtMs = (root["exportedAtMs"] as? Number)?.toLong() ?: 0L
        val foldersRaw = root["folders"] as? List<*> ?: emptyList<Any?>()
        val folders = foldersRaw.map { item ->
            val obj = item as? Map<*, *> ?: throw IllegalArgumentException("Invalid folder record")
            FolderEntry(
                id = obj["id"] as? String ?: throw IllegalArgumentException("Missing folder id"),
                title = obj["title"] as? String ?: throw IllegalArgumentException("Missing folder title"),
                parentId = obj["parentId"] as? String,
            )
        }
        val sketchesRaw = root["sketches"] as? List<*> ?: emptyList<Any?>()
        val sketches = sketchesRaw.map { item ->
            val obj = item as? Map<*, *> ?: throw IllegalArgumentException("Invalid sketch record")
            SketchEntry(
                id = obj["id"] as? String ?: throw IllegalArgumentException("Missing sketch id"),
                title = obj["title"] as? String ?: throw IllegalArgumentException("Missing sketch title"),
                folderId = obj["folderId"] as? String,
                pinned = obj["pinned"] as? Boolean ?: false,
                paperGridWire = (obj["paperGrid"] as? Number)?.toInt() ?: 0,
                modifiedAtMs = (obj["modifiedAtMs"] as? Number)?.toLong() ?: 0L,
                fileName = obj["fileName"] as? String ?: throw IllegalArgumentException("Missing sketch fileName"),
            )
        }
        return Manifest(version, exportedAtMs, folders, sketches)
    }

    private fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format("\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** Minimal strict RFC-8259 JSON subset parser (objects, arrays, strings, longs, booleans, null). */
    private class JsonReader(private val s: String) {
        private var i = 0

        private fun skipWs() {
            while (i < s.length && s[i] in " \t\r\n") i++
        }

        private fun expect(ch: Char) {
            skipWs()
            if (i >= s.length || s[i] != ch) throw IllegalArgumentException("Expected '$ch' at $i")
            i++
        }

        fun readObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return map }
            while (true) {
                val key = readString()
                expect(':')
                map[key] = readValue()
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("Unterminated object")
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return map }
                    else -> throw IllegalArgumentException("Unexpected '${s[i]}' at $i")
                }
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return list }
            while (true) {
                list.add(readValue())
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("Unterminated array")
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return list }
                    else -> throw IllegalArgumentException("Unexpected '${s[i]}' at $i")
                }
            }
        }

        private fun readValue(): Any? {
            skipWs()
            if (i >= s.length) throw IllegalArgumentException("Unexpected EOF")
            return when (s[i]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { consumeLiteral("true"); true }
                'f' -> { consumeLiteral("false"); false }
                'n' -> { consumeLiteral("null"); null }
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Unexpected '${s[i]}' at $i")
            }
        }

        private fun consumeLiteral(lit: String) {
            if (!s.startsWith(lit, i)) throw IllegalArgumentException("Expected $lit at $i")
            i += lit.length
        }

        private fun readNumber(): Number {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && s[i] in '0'..'9') i++
            return s.substring(start, i).toLong()
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (i < s.length) {
                val ch = s[i++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) throw IllegalArgumentException("Bad escape")
                        when (val esc = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("Bad unicode escape")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("Unknown escape \\$esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }
    }
}
