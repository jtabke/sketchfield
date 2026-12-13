package org.sketchfield.prototype.editor

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Local organization only. Sketch IDs and physical sketch paths do not depend on this tree. */
internal class SketchFolders(private val root: Path) {
    data class Folder(val id: UUID, val title: String, val parent: UUID?) : Sketchbook.Item

    private val slots = root.resolve("folders-v1")

    fun all(): Map<UUID, Folder> = try {
        Files.newDirectoryStream(slots).use { files ->
            files.mapNotNull { file ->
                val id = Sketchbook.parseId(file.fileName.toString()) ?: return@mapNotNull null
                // An unreadable folder must not make the user's sketches disappear.
                val folder = runCatching { read(file, id) }.getOrNull() ?: return@mapNotNull null
                id to folder
            }.toMap()
        }
    } catch (_: NoSuchFileException) { emptyMap() }

    fun checkFolder(id: UUID?) {
        if (id != null) read(slots.resolve(id.toString()), id)
    }

    fun membership(directory: Path): UUID? = try {
        val file = directory.resolve(MEMBERSHIP)
        if (Files.size(file) != 36L) null else Sketchbook.parseId(Files.readAllBytes(file).toString(Charsets.UTF_8))
    } catch (_: Exception) { null }

    fun assign(directory: Path, folder: UUID?) {
        val target = directory.resolve(MEMBERSHIP)
        if (folder == null) Files.deleteIfExists(target)
        else {
            checkFolder(folder)
            replace(target, folder.toString())
        }
    }

    fun create(title: String, parent: UUID?) {
        checkFolder(parent)
        val id = UUID.randomUUID()
        store(id, parent, title)
    }

    fun rename(id: UUID, title: String) {
        val folder = read(slots.resolve(id.toString()), id)
        store(id, folder.parent, title)
    }

    fun move(id: UUID, targetParent: UUID?) {
        val folder = read(slots.resolve(id.toString()), id)
        if (folder.parent == targetParent) return
        val existing = all()
        var ancestor = targetParent
        val seen = HashSet<UUID>()
        while (ancestor != null) {
            require(ancestor != id && seen.add(ancestor)) { "Cannot move a folder into itself" }
            val node = existing[ancestor] ?: throw IllegalArgumentException("Unknown destination folder")
            ancestor = node.parent
        }
        store(id, targetParent, folder.title)
    }

    fun delete(id: UUID, sketchDirectories: Collection<Path>) {
        val file = slots.resolve(id.toString())
        read(file, id)
        check(all().values.none { it.parent == id }) { "Folder contains subfolders" }
        check(sketchDirectories.none { membership(it) == id }) { "Folder contains sketches" }
        Files.delete(file)
    }

    private fun store(id: UUID, parent: UUID?, title: String) {
        require(validTitle(title) == title)
        require(all().values.none { it.id != id && it.parent == parent && it.title.equals(title, ignoreCase = true) })
        Files.createDirectories(slots)
        replace(slots.resolve(id.toString()), (parent?.toString() ?: "-") + "\n" + title)
    }

    private fun read(path: Path, id: UUID): Folder {
        check(Files.size(path) in 3L..(37L + 3L * Sketchbook.TITLE_LIMIT))
        val parts = Files.readAllBytes(path).toString(Charsets.UTF_8).split('\n', limit = 2)
        check(parts.size == 2 && validTitle(parts[1]) == parts[1])
        val parent = if (parts[0] == "-") null else checkNotNull(Sketchbook.parseId(parts[0]))
        return Folder(id, parts[1], parent)
    }

    private fun replace(target: Path, content: String) {
        val stage = target.resolveSibling("${target.fileName}.pending")
        try {
            Files.write(stage, content.toByteArray(Charsets.UTF_8))
            Files.move(stage, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(stage) }
            throw e
        }
    }

    companion object {
        private const val MEMBERSHIP = "folder-v1"
        fun validTitle(title: String) = Sketchbook.validTitle(title)?.takeUnless { '/' in it || '\\' in it }
    }
}
