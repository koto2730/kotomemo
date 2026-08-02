package com.ictglabo.kotomemo.framework.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.ictglabo.kotomemo.adapter.controller.EditorController
import com.ictglabo.kotomemo.entity.ApiPreset
import com.ictglabo.kotomemo.entity.AppConfig
import com.ictglabo.kotomemo.entity.Contents
import com.ictglabo.kotomemo.entity.LineEnding
import com.ictglabo.kotomemo.entity.ResponseTarget
import com.ictglabo.kotomemo.usecase.BulkIndentCommand
import com.ictglabo.kotomemo.usecase.FindMatchesCommand
import com.ictglabo.kotomemo.usecase.ReplaceAllCommand
import com.ictglabo.kotomemo.usecase.SendRequestCommand
import java.awt.image.BufferedImage
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO
import kotlin.concurrent.thread

/**
 * Which pane the tab currently shows.
 *   TEXT   - the BasicTextField editor (default).
 *   IMAGES - a grid view of files in the shared attachments folder
 *            next to the buffer's saved file. Used to skim / view
 *            screenshots the user pasted in via Ctrl+V while editing.
 */
enum class TabViewMode { TEXT, IMAGES }

/**
 * Per-tab editor state. Uses the legacy BasicTextField API (TextFieldValue
 * + applyText) - the state-based modern API in Compose Multiplatform 1.10
 * broke desktop IME composition (Japanese conversion, etc.), so we live
 * on the legacy path until the new API's desktop IME story matures
 * upstream.
 */
class TabState(initial: Contents) {
    var contents by mutableStateOf(initial)
    var fieldValue by mutableStateOf(TextFieldValue(initial.text))
    var viewMode by mutableStateOf(TabViewMode.TEXT)

    private val undoStack = ArrayDeque<TextFieldValue>()
    private val redoStack = ArrayDeque<TextFieldValue>()
    private val maxHistory = 200

    fun applyText(newValue: TextFieldValue) {
        if (newValue.text != fieldValue.text) {
            undoStack.addLast(fieldValue)
            if (undoStack.size > maxHistory) undoStack.removeFirst()
            redoStack.clear()
            contents = contents.withText(newValue.text)
        }
        fieldValue = newValue
    }

    /**
     * Swap the underlying Contents. Save reuses this with identical text
     * just to refresh isDirty / path metadata - preserve the caret in
     * that case so BasicTextField's internal scroll-to-caret does not
     * snap the view to the top after every Ctrl+S.
     */
    fun replaceContents(newContents: Contents) {
        val sameText = newContents.text == fieldValue.text
        contents = newContents
        if (!sameText) {
            fieldValue = TextFieldValue(newContents.text)
            undoStack.clear()
            redoStack.clear()
        }
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun undo() {
        if (undoStack.isEmpty()) return
        redoStack.addLast(fieldValue)
        val prev = undoStack.removeLast()
        fieldValue = prev
        contents = contents.copy(text = prev.text, isDirty = true)
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        undoStack.addLast(fieldValue)
        val next = redoStack.removeLast()
        fieldValue = next
        contents = contents.copy(text = next.text, isDirty = true)
    }
}

class EditorState(
    private val controller: EditorController,
    private val bulkIndentCommand: BulkIndentCommand = BulkIndentCommand(),
    private val findMatchesCommand: FindMatchesCommand = FindMatchesCommand(),
    private val replaceAllCommand: ReplaceAllCommand = ReplaceAllCommand(),
) {
    val tabs = mutableStateListOf<TabState>()
    var selectedIndex by mutableStateOf(-1)
    var editorFont by mutableStateOf(EditorFont())
    var zoomPercent by mutableStateOf(100)
    val finder = FinderState()
    var appConfig by mutableStateOf(AppConfig.EMPTY)
    var sendBusy by mutableStateOf(false)
    var sendStatus by mutableStateOf<String?>(null)
    var presetDialogOpen by mutableStateOf(false)
    var sendPaletteOpen by mutableStateOf(false)
    /** Set when the user tried to paste an image into an Untitled tab.
     * AppWindow renders SaveFirstDialog while this is non-null so the
     * user can Save-then-attach in one flow. */
    var pendingImageForAttach by mutableStateOf<BufferedImage?>(null)

    val effectiveFontSize: Int
        get() = ((editorFont.size * zoomPercent) / 100).coerceAtLeast(EditorFont.MIN_SIZE)

    val current: TabState? get() = tabs.getOrNull(selectedIndex)

    /**
     * BasicTextField's onValueChange wrapper - routes every genuine user
     * interaction (typing, click/drag selection, arrow-key navigation)
     * through here so the Find/Replace scope can track the live
     * selection instead of staying frozen at whatever was selected when
     * the bar was opened. Only a *selection-only* change (no text edit)
     * updates the scope: typing while a scope is active shouldn't drop
     * it just because the caret also moved as a side effect of typing.
     *
     * This never sees Find/Replace's own selection changes
     * (runFind/runReplaceOne/runReplaceAll mutate tab.fieldValue
     * directly rather than going through onValueChange - Compose only
     * invokes onValueChange for real input-system interaction, not a
     * programmatic value= change), unlike kotoshelf's CodeMirror
     * equivalent where the view's updateListener fires unconditionally
     * and needs its own "was this our own dispatch" guard. It does,
     * however, see spurious calls of its own: moving focus to the Find
     * bar's query field blurs this BasicTextField, which fires
     * onValueChange one or more times with the selection collapsed as a
     * side effect of losing focus - not of the user deselecting
     * anything. finder.armed (only set true once the editor regains
     * real focus - see onEditorFocusChanged below) gates this so none of
     * those blur-driven calls can touch scope.
     */
    fun applyTabValue(tab: TabState, newValue: TextFieldValue) {
        val textChanged = newValue.text != tab.fieldValue.text
        val selectionChanged = newValue.selection != tab.fieldValue.selection
        tab.applyText(newValue)
        if (finder.visible && finder.armed && !textChanged && selectionChanged) {
            val sel = newValue.selection
            finder.scope = if (sel.collapsed) null else sel.min until sel.max
        }
    }

    /** Wired from EditorPane's Modifier.onFocusChanged on each tab's
     * BasicTextField. Real focus landing back on the editor (as opposed
     * to the Find/Replace bar's own fields) is the signal that arms live
     * scope tracking in applyTabValue - see finder.armed for why a
     * simple "skip the next call" flag wasn't reliable enough.
     *
     * Known remaining gap (tracked as a GitHub issue, not yet root-
     * caused): after the scope clears once (e.g. clicking elsewhere to
     * deselect) and armed is already true, making a brand new selection
     * can still fail to re-populate finder.scope, leaving Replace All
     * scoped to the whole document until the bar is closed and reopened.
     * The initial "select before opening the bar, then Replace All"
     * workflow this feature was requested for works correctly; this gap
     * is specifically about re-scoping to a second selection made after
     * the bar is already open. */
    fun onEditorFocusChanged(tab: TabState, focused: Boolean) {
        if (focused && tab === current) {
            finder.armed = true
        }
    }

    init {
        newTab()
        appConfig = controller.loadConfig()
    }

    fun reloadConfig() {
        appConfig = controller.loadConfig()
    }

    fun saveConfig(newConfig: AppConfig) {
        controller.saveConfig(newConfig)
        appConfig = newConfig
    }

    fun sendWithPreset(preset: ApiPreset) {
        if (sendBusy) return
        val tab = current ?: return
        val sel = tab.fieldValue.selection
        val selectedText = if (sel.collapsed) tab.fieldValue.text
        else tab.fieldValue.text.substring(sel.min, sel.max)
        val filename = tab.contents.displayName
        sendBusy = true
        sendStatus = "Sending to '${preset.name}'…"
        thread(name = "kotomemo-send", isDaemon = true) {
            val out = controller.send(
                SendRequestCommand.Input(
                    preset = preset,
                    selection = selectedText,
                    filename = filename,
                    tokens = appConfig.tokens,
                ),
            )
            handleSendResult(preset, sel.min, sel.max, out)
        }
    }

    private fun handleSendResult(
        preset: ApiPreset,
        selStart: Int,
        selEnd: Int,
        out: SendRequestCommand.Output,
    ) {
        when (out) {
            is SendRequestCommand.Output.Failure -> {
                // The status bar is the only place a failed send shows up, so
                // fold in a snippet of the response body - "HTTP 400" alone
                // gives no hint that e.g. the body template produced invalid
                // JSON, which the server's error message usually says outright.
                val bodySnippet = out.rawBody
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                    ?.take(160)
                sendStatus = if (bodySnippet.isNullOrEmpty()) {
                    "Send failed: ${out.message}"
                } else {
                    "Send failed: ${out.message} - $bodySnippet"
                }
            }
            is SendRequestCommand.Output.Success -> {
                sendStatus = "Send OK (${out.status})"
                when (preset.responseTarget) {
                    ResponseTarget.NewTab -> {
                        val empty = controller.newContents().copy(text = out.extracted, isDirty = true)
                        tabs += TabState(empty)
                        selectedIndex = tabs.lastIndex
                    }
                    ResponseTarget.AfterSelection -> insertAfterSelection(selStart, selEnd, out.extracted)
                    ResponseTarget.StatusOnly -> Unit
                }
            }
        }
        sendBusy = false
    }

    private fun insertAfterSelection(selStart: Int, selEnd: Int, response: String) {
        val tab = current ?: return
        // HTTP servers default to CRLF. Normalise to LF so the buffer
        // invariant (logical LF only) holds.
        val normalizedResponse = response.replace("\r\n", "\n").replace("\r", "\n")
        val text = tab.fieldValue.text
        val end = selEnd.coerceIn(0, text.length)
        // ensure we land at the start of the next line: insert a newline if needed
        val needsNewlineBefore = end > 0 && text[end - 1] != '\n'
        val needsNewlineAfter = !normalizedResponse.endsWith('\n')
        val payload = buildString {
            if (needsNewlineBefore) append('\n')
            append(normalizedResponse)
            if (needsNewlineAfter) append('\n')
        }
        val newText = text.substring(0, end) + payload + text.substring(end)
        // Restore the original selection (offsets unaffected because insertion is to the right of selEnd)
        tab.applyText(TextFieldValue(newText, TextRange(selStart, selEnd)))
    }

    fun newTab() {
        tabs += TabState(controller.newContents())
        selectedIndex = tabs.lastIndex
    }

    fun openFile(path: Path) {
        val loaded = controller.open(path)
        val existing = tabs.indexOfFirst { it.contents.filePath == path }
        if (existing >= 0) {
            tabs[existing].replaceContents(loaded)
            selectedIndex = existing
        } else {
            tabs += TabState(loaded)
            selectedIndex = tabs.lastIndex
        }
    }

    fun openOrPrepare(path: Path) {
        if (Files.exists(path)) {
            openFile(path)
        } else {
            val empty = controller.newContents().copy(filePath = path)
            tabs += TabState(empty)
            selectedIndex = tabs.lastIndex
        }
    }

    fun closeInitialEmptyIfPossible() {
        if (tabs.size > 1 && tabs[0].contents.filePath == null && tabs[0].contents.text.isEmpty()) {
            tabs.removeAt(0)
            if (selectedIndex > 0) selectedIndex -= 1
        }
    }

    fun saveCurrent(targetPath: Path? = null) {
        val tab = current ?: return
        val path = targetPath ?: tab.contents.filePath ?: return
        val saved = controller.save(tab.contents, path)
        tab.replaceContents(saved)
    }

    fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        tabs.removeAt(index)
        if (tabs.isEmpty()) {
            newTab()
        } else if (selectedIndex >= tabs.size) {
            selectedIndex = tabs.lastIndex
        }
    }

    fun setLineEnding(le: LineEnding) {
        val tab = current ?: return
        tab.contents = tab.contents.copy(lineEnding = le, isDirty = true)
    }

    fun setBom(withBom: Boolean) {
        val tab = current ?: return
        tab.contents = tab.contents.copy(hasBom = withBom, isDirty = true)
    }

    fun setCharset(charset: Charset) {
        val tab = current ?: return
        tab.contents = tab.contents.copy(charset = charset, isDirty = true)
    }

    fun setFontFamily(family: EditorFont.Family) {
        editorFont = editorFont.copy(family = family)
    }

    fun setFontSize(size: Int) {
        editorFont = editorFont.copy(size = size.coerceIn(EditorFont.MIN_SIZE, EditorFont.MAX_SIZE))
    }

    fun zoomIn() { zoomPercent = (zoomPercent + 10).coerceAtMost(500) }
    fun zoomOut() { zoomPercent = (zoomPercent - 10).coerceAtLeast(50) }
    fun zoomReset() { zoomPercent = 100 }

    fun showTextView() {
        current?.viewMode = TabViewMode.TEXT
    }

    fun showImagesView() {
        current?.viewMode = TabViewMode.IMAGES
    }

    fun selectAll() {
        val tab = current ?: return
        val len = tab.fieldValue.text.length
        tab.fieldValue = tab.fieldValue.copy(selection = TextRange(0, len))
    }

    fun copySelection() {
        val tab = current ?: return
        val sel = tab.fieldValue.selection
        if (sel.collapsed) return
        ClipboardBridge.copy(tab.fieldValue.text.substring(sel.min, sel.max))
    }

    fun cutSelection() {
        val tab = current ?: return
        val sel = tab.fieldValue.selection
        if (sel.collapsed) return
        val text = tab.fieldValue.text
        ClipboardBridge.copy(text.substring(sel.min, sel.max))
        val newText = text.removeRange(sel.min, sel.max)
        tab.applyText(TextFieldValue(newText, TextRange(sel.min)))
    }

    fun pasteAtCursor() {
        val tab = current ?: return
        // Image paste first: screenshots / bitmap clipboard content go to
        // the shared attachments folder next to the current file, and a
        // "[img: filename.png]" reference is inserted at the caret so the
        // context remains discoverable in Text view. IMAGES view surfaces
        // the file itself.
        val clipboardImage = ClipboardBridge.pasteImage()
        if (clipboardImage != null) {
            pasteImage(tab, clipboardImage)
            return
        }
        // Text fallback: Windows clipboard hands us CRLF line breaks;
        // normalise to LF so the buffer invariant (logical LF only) holds.
        val payload = ClipboardBridge.paste()
            ?.replace("\r\n", "\n")
            ?.replace("\r", "\n")
            ?: return
        val sel = tab.fieldValue.selection
        val text = tab.fieldValue.text
        val newText = text.substring(0, sel.min) + payload + text.substring(sel.max)
        val cursor = sel.min + payload.length
        tab.applyText(TextFieldValue(newText, TextRange(cursor)))
    }

    private fun pasteImage(tab: TabState, image: BufferedImage) {
        val folder = AttachmentsPath.folderFor(tab, appConfig)
        if (folder == null) {
            // Cache the image and let SaveFirstDialog (rendered in AppWindow)
            // walk the user through Save + retry.
            pendingImageForAttach = image
            return
        }
        savePastedImage(tab, folder, image)
    }

    /**
     * Called by SaveFirstDialog after the user picked a filename and the
     * buffer was successfully saved. Attaches the previously-pending image
     * to the (now-saved) tab.
     */
    fun attachPendingImage() {
        val image = pendingImageForAttach ?: return
        pendingImageForAttach = null
        val tab = current ?: return
        val folder = AttachmentsPath.folderFor(tab, appConfig) ?: return
        savePastedImage(tab, folder, image)
    }

    fun cancelPendingImage() {
        pendingImageForAttach = null
    }

    private fun savePastedImage(tab: TabState, folder: java.nio.file.Path, image: BufferedImage) {
        try {
            Files.createDirectories(folder)
            val filename = "img-" +
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) +
                ".png"
            val target = folder.resolve(filename)
            ImageIO.write(image, "png", target.toFile())
            val reference = "[img: $filename]"
            val sel = tab.fieldValue.selection
            val text = tab.fieldValue.text
            val newText = text.substring(0, sel.min) + reference + text.substring(sel.max)
            val cursor = sel.min + reference.length
            tab.applyText(TextFieldValue(newText, TextRange(cursor)))
            sendStatus = "Attached $filename"
        } catch (e: Exception) {
            sendStatus = "Failed to attach image: ${e.message}"
        }
    }

    fun bulkIndent(outdent: Boolean): Boolean {
        val tab = current ?: return false
        val sel = tab.fieldValue.selection
        if (sel.collapsed || !tab.fieldValue.text.substring(sel.min, sel.max).contains('\n')) {
            return false
        }
        val mode = if (outdent) BulkIndentCommand.Mode.Outdent else BulkIndentCommand.Mode.Indent
        val r = bulkIndentCommand.execute(
            BulkIndentCommand.Input(tab.fieldValue.text, sel.min, sel.max, mode),
        )
        tab.applyText(TextFieldValue(r.text, TextRange(r.selectionStart, r.selectionEnd)))
        return true
    }

    fun runFind() {
        val tab = current ?: return
        val fullText = tab.fieldValue.text
        val scope = finder.scope
        val searchFrom = scope?.first ?: 0
        val searchTo = scope?.let { it.last + 1 } ?: fullText.length
        // Matches are found within the scoped substring, then offset back
        // into full-document coordinates - the selection they drive has
        // to land in the real document, not the substring.
        val matches = findMatchesCommand.execute(
            FindMatchesCommand.Input(
                text = fullText.substring(searchFrom, searchTo),
                query = finder.query,
                regex = finder.regex,
                caseSensitive = finder.caseSensitive,
            ),
        ).map { IntRange(it.first + searchFrom, it.last + searchFrom) }
        finder.lastMatchCount = matches.size
        finder.lastReplaceCount = -1
        if (matches.isEmpty()) {
            finder.wrappedAround = false
            return
        }
        val cursor = tab.fieldValue.selection.max
        // A cursor outside the scope (e.g. right after opening Find with
        // a fresh selection) shouldn't suppress every match; treat it as
        // "start of scope" so the first match in range is still found.
        val effectiveCursor = if (cursor < searchFrom || cursor > searchTo) searchFrom else cursor
        val nextAfter = matches.firstOrNull { it.first >= effectiveCursor }
        val target = nextAfter ?: matches.first()
        finder.wrappedAround = nextAfter == null
        tab.fieldValue = tab.fieldValue.copy(
            selection = TextRange(target.first, target.last + 1),
        )
    }

    fun runReplaceOne() {
        val tab = current ?: return
        val sel = tab.fieldValue.selection
        if (sel.collapsed) {
            runFind()
            return
        }
        val text = tab.fieldValue.text
        val selectedText = text.substring(sel.min, sel.max)
        val matchesInSelection = findMatchesCommand.execute(
            FindMatchesCommand.Input(
                text = selectedText,
                query = finder.query,
                regex = finder.regex,
                caseSensitive = finder.caseSensitive,
            ),
        )
        val isFullMatch = matchesInSelection.size == 1 &&
            matchesInSelection[0].first == 0 &&
            matchesInSelection[0].last == selectedText.length - 1
        if (!isFullMatch) {
            runFind()
            return
        }
        val r = replaceAllCommand.execute(
            ReplaceAllCommand.Input(
                text = selectedText,
                query = finder.query,
                replacement = finder.replacement,
                regex = finder.regex,
                caseSensitive = finder.caseSensitive,
            ),
        )
        val newText = text.substring(0, sel.min) + r.text + text.substring(sel.max)
        val cursor = sel.min + r.text.length
        tab.applyText(TextFieldValue(newText, TextRange(cursor)))
        runFind()
        finder.lastReplaceCount = 1
    }

    fun runReplaceAll() {
        val tab = current ?: return
        val fullText = tab.fieldValue.text
        val scope = finder.scope
        if (scope == null) {
            val r = replaceAllCommand.execute(
                ReplaceAllCommand.Input(
                    text = fullText,
                    query = finder.query,
                    replacement = finder.replacement,
                    regex = finder.regex,
                    caseSensitive = finder.caseSensitive,
                ),
            )
            finder.lastReplaceCount = r.count
            if (r.count > 0) {
                tab.applyText(TextFieldValue(r.text, TextRange(0)))
            }
            return
        }
        // Scoped: replace only within the captured range, splice the
        // result back in, and leave the (possibly resized) range
        // selected so it's visible what was actually touched.
        val from = scope.first
        val to = scope.last + 1
        val r = replaceAllCommand.execute(
            ReplaceAllCommand.Input(
                text = fullText.substring(from, to),
                query = finder.query,
                replacement = finder.replacement,
                regex = finder.regex,
                caseSensitive = finder.caseSensitive,
            ),
        )
        finder.lastReplaceCount = r.count
        if (r.count > 0) {
            val newText = fullText.substring(0, from) + r.text + fullText.substring(to)
            val newScopeEnd = from + r.text.length
            finder.scope = from until newScopeEnd
            tab.applyText(TextFieldValue(newText, TextRange(from, newScopeEnd)))
        }
    }
}
