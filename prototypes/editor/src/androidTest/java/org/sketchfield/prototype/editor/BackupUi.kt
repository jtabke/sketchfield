package org.sketchfield.prototype.editor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.KeyEvent
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.io.DataInputStream
import java.nio.file.Files
import java.util.concurrent.FutureTask

/** Drive the real toolbar, overflow and API 31 document picker, not an intercepted Intent. */
internal class EditorUi(val runner: RedrawCheck) {
    private val automation = runner.uiAutomation.apply {
        serviceInfo = serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
    }

    private fun find(node: Node?, matches: (Node) -> Boolean): Node? {
        node ?: return null
        if (matches(node)) return node
        for (i in 0 until node.childCount) find(node.getChild(i), matches)?.let { return it }
        return null
    }

    fun await(label: String, matches: (Node) -> Boolean): Node {
        val until = SystemClock.uptimeMillis() + 8_000
        do {
            find(automation.rootInActiveWindow, matches)?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < until)
        error("Missing $label in ${automation.rootInActiveWindow?.packageName}")
    }

    private fun button(node: Node): Node? {
        var candidate: Node? = node
        while (candidate != null && !candidate.isClickable) candidate = candidate.parent
        return candidate?.takeIf { it.isEnabled && it.isVisibleToUser }
    }

    private fun click(node: Node) = check(checkNotNull(button(node)).performAction(Node.ACTION_CLICK))

    // The same label can also be the static toolbar title behind an opening drawer.
    fun select(label: String) = click(await(label) {
        it.isVisibleToUser && it.text?.toString().equals(label, ignoreCase = true) && button(it) != null
    })
    fun undo(activity: Activity) = runner.tap(runner.bounds(activity, R.id.undo))

    fun more(activity: Activity) = runner.tap(runner.bounds(activity, R.id.more))

    fun redo(activity: Activity) {
        if (activity is NamedEditorActivity) runner.tap(runner.bounds(activity, R.id.redo))
        else {
            more(activity)
            select(runner.targetContext.getString(R.string.redo))
        }
        awaitEditor(activity)
    }

    fun awaitEditor(activity: Activity, focusId: Int? = null) {
        val until = SystemClock.uptimeMillis() + 5_000
        do {
            val focused = FutureTask {
                activity.hasWindowFocus() && (focusId == null || activity.currentFocus?.id == focusId)
            }.also(runner::runOnMainSync).get()
            if (focused) return
            SystemClock.sleep(20)
        } while (SystemClock.uptimeMillis() < until)
        error("Editor did not regain focus after More (expected view ID $focusId)")
    }

    fun checkRedo(activity: Activity, enabled: Boolean) {
        if (activity is NamedEditorActivity) runner.runOnMainSync {
            val redo = activity.findViewById<View>(R.id.redo)
            check(redo.isShown && redo.isEnabled == enabled)
        } else checkMenuItem(activity, runner.targetContext.getString(R.string.redo), enabled)
    }

    fun checkMenuItem(activity: Activity, label: String, enabled: Boolean) {
        more(activity)
        val node = await(label) { it.text?.toString() == label && it.isVisibleToUser }
        check((button(node) != null) == enabled) { "$label: expected enabled=$enabled, found $node" }
        runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitEditor(activity)
    }

    fun filename(revision: Long, suffix: String = ".sf-backup"): String =
        await("synthetic filename") { it.className == "android.widget.EditText" }.text.toString().also {
            check(it.startsWith("synthetic-r$revision-") && it.endsWith(suffix)) { "Unexpected picker filename: $it" }
        }
    fun documents() = await("system picker") { it.packageName?.toString()?.endsWith(".documentsui") == true }
    fun chooseTestRoot() {
        documents()
        click(await("DocumentsUI drawer") { it.contentDescription?.toString() == "Show roots" })
        select(SyntheticDocuments.TITLE)
    }
    fun cancelPicker(editor: Activity) {
        documents()
        // Back may dismiss just the keyboard/drawer. But the accessibility root can also lag a
        // real cancellation. Do not send a second Back into the returning editor and expose Home.
        repeat(3) {
            automation.waitForIdle(350, 4_000)
            if (automation.rootInActiveWindow?.packageName?.toString()?.endsWith(".documentsui") == true) {
                check(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            }
            val until = SystemClock.uptimeMillis() + 2_000
            do {
                var returned = false
                runner.runOnMainSync { returned = editor.hasWindowFocus() }
                if (returned) return
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < until)
        }
        error("Editor did not regain focus after canceling the document picker")
    }

    fun awaitBackupNotice(expected: String) {
        val app = runner.targetContext.applicationContext as EditorApplication
        val until = SystemClock.uptimeMillis() + 12_000
        var actual: String? = null
        do {
            runner.runOnMainSync { actual = app.backups.notice }
            if (actual == expected) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < until)
        error("Expected backup notice '$expected', got '$actual'")
    }

    // Test provider IDs equal the generated names. Use only the URI grant from the picker.
    fun pickedUri(name: String) = DocumentsContract.buildDocumentUri("${runner.context.packageName}.backups", name)

    fun verifyPickedBytes(name: String, expected: ByteArray) {
        DataInputStream(checkNotNull(runner.targetContext.contentResolver.openInputStream(pickedUri(name)))).use { input ->
            val buffer = ByteArray(expected.size)
            input.readFully(buffer)
            check(expected.contentEquals(buffer) && input.read() == -1) { "Provider bytes differ from checkpoint" }
        }
    }
}

internal fun RedrawCheck.checkBackup(coldReopen: Boolean): String {
    val app = targetContext.applicationContext as UiCheckApplication
    app.backupTrial = true // Fail closed: these are never the manual or checkpoint-runner sheets.
    val originalFile = app.sketchDirectory().resolve(PrototypeCheckpoint.NAME)
    val copyFile = app.sketchDirectory(Sheet.RECOVERED).resolve(PrototypeCheckpoint.NAME)
    if (!coldReopen) { Files.deleteIfExists(originalFile); Files.deleteIfExists(copyFile) }
    var original = freshSheet()
    val ui = EditorUi(this)
    val at = grid(original)
    val line = at(3, 3)
    val originalDot = at(6, 6)
    val copyDot = at(8, 8)
    fun saved(activity: Activity) = StatusChanges(this, activity).use { it.await(R.string.saved) }
    fun menu(activity: Activity, label: String) {
        tap(bounds(activity, R.id.more))
        ui.select(label)
    }
    fun openCopy(): Activity {
        val monitor = addMonitor(RecoveredActivity::class.java.name, null, false)
        menu(original, targetContext.getString(R.string.open_copy))
        return checkNotNull(waitForMonitorWithTimeout(monitor, 8_000)) { "Recovered editor did not open" }
            .also { waitForIdleSync(); saved(it) }
    }
    if (coldReopen) {
        saved(original)
        expect("cold original", listOf(line, originalDot), listOf(copyDot))
        openCopy()
        expect("cold recovered edits", listOf(line, copyDot), listOf(originalDot))
        return "independent original and recovered ink in a new process"
    }

    StatusChanges(this, original).use { it.await(R.string.new_sheet) }
    contact(NIB, at(2, 3), at(4, 3), via = line)
    saved(original)
    val savedLine = Files.readAllBytes(originalFile)
    val export = targetContext.getString(R.string.export_saved, 1L)
    val restore = targetContext.getString(R.string.restore_copy)
    menu(original, export)
    ui.cancelPicker(original)
    ui.awaitBackupNotice(targetContext.getString(R.string.picker_canceled))
    check(savedLine.contentEquals(Files.readAllBytes(originalFile)))
    menu(original, export)
    ui.chooseTestRoot()
    val name = ui.filename(1)
    val recreated = addMonitor(EditorActivity::class.java.name, null, false)
    runOnMainSync { original.recreate() } // Deliver the outstanding CREATE result to a new Activity.
    ui.select("Save")
    original = checkNotNull(waitForMonitorWithTimeout(recreated, 8_000)) { "Editor did not recreate" }
        .also { check(it !== original) }
    ui.awaitBackupNotice(targetContext.getString(R.string.export_ok, 1L))
    waitForIdleSync()
    contact(NIB, originalDot)
    saved(original)
    val beforeRestore = Files.readAllBytes(originalFile)
    check(!savedLine.contentEquals(beforeRestore))
    menu(original, restore)
    ui.cancelPicker(original)
    ui.awaitBackupNotice(targetContext.getString(R.string.picker_canceled))
    check(!Files.exists(copyFile))
    menu(original, restore)
    ui.chooseTestRoot()
    ui.select(name)
    ui.awaitBackupNotice(targetContext.getString(R.string.restore_ok, 1L))
    check(savedLine.contentEquals(Files.readAllBytes(copyFile)))
    check(beforeRestore.contentEquals(Files.readAllBytes(originalFile)))
    expect("restore did not switch the original", listOf(line, originalDot), listOf(copyDot))
    val recovered = openCopy()
    runOnMainSync { check(!recovered.findViewById<View>(R.id.undo).isEnabled) }
    ui.checkRedo(recovered, enabled = false)
    expect("recovered Saved r1", listOf(line), listOf(originalDot, copyDot))
    contact(NIB, copyDot)
    saved(recovered)
    expect("draw on recovered copy", listOf(line, copyDot), listOf(originalDot))
    // Both slots are now at revision 2, but they contain different dots. Export must use THIS slot.
    menu(recovered, targetContext.getString(R.string.export_saved, 2L))
    ui.chooseTestRoot()
    val editedName = ui.filename(2)
    ui.select("Save")
    ui.awaitBackupNotice(targetContext.getString(R.string.export_ok, 2L))
    ui.verifyPickedBytes(editedName, Files.readAllBytes(copyFile))
    menu(recovered, targetContext.getString(R.string.back_to_original))
    expect("return to unchanged original", listOf(line, originalDot), listOf(copyDot))
    check(beforeRestore.contentEquals(Files.readAllBytes(originalFile)))
    ui.verifyPickedBytes(name, savedLine) // Restore and drawing in the copy never wrote back to the selected source.
    return "system CREATE/OPEN pickers, cancellation, recreation and separately editable restore"
}
