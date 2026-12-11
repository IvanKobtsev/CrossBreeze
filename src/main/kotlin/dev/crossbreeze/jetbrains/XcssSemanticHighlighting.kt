package dev.crossbreeze.jetbrains

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.SemanticTokens
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentIdentifier

/** A source snapshot avoids racing the platform's buffered didChange notification. */
internal class XcssSemanticTokensParams(document: TextDocumentIdentifier, val sourceText: String) :
    SemanticTokensParams(document)

internal data class XcssSemanticRange(val start: Int, val end: Int, val key: TextAttributesKey)

/** Own only our semantic ranges. The lexical highlighter and other plugins remain independent. */
internal class XcssSemanticHighlightSet(project: Project, private val document: Document) : Disposable {
    private val markup = DocumentMarkupModel.forDocument(document, project, true)
    internal val highlighters = mutableListOf<RangeHighlighter>()

    fun apply(ranges: List<XcssSemanticRange>) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val reusable = highlighters.filter { it.isValid }.groupBy {
            XcssSemanticRange(it.startOffset, it.endOffset, it.textAttributesKey!!)
        }.mapValues { it.value.toMutableList() }
        val next = ranges.distinct().map { range ->
            reusable[range]?.removeFirstOrNull() ?: markup.addRangeHighlighter(
                range.key, range.start, range.end, HighlighterLayer.ADDITIONAL_SYNTAX,
                HighlighterTargetArea.EXACT_RANGE
            )
        }
        // One EDT turn, with replacements installed before obsolete ranges disappear.
        val retained = next.toHashSet()
        highlighters.filter { it !in retained }.forEach { markup.removeHighlighter(it) }
        highlighters.clear()
        highlighters.addAll(next)
    }

    override fun dispose() {
        highlighters.forEach { markup.removeHighlighter(it) }
        highlighters.clear()
    }
}

/** Returns null for a malformed/stale response; an empty list is a valid removal. */
internal fun decodeXcssSemanticTokens(document: Document, data: List<Int>, legend: List<String>): List<XcssSemanticRange>? {
    if (data.size % 5 != 0) return null
    val result = mutableListOf<XcssSemanticRange>()
    var line = 0L
    var character = 0L
    for (token in data.chunked(5)) {
        val (deltaLine, deltaCharacter, length, type, modifiers) = token
        if (deltaLine < 0 || deltaCharacter < 0 || length <= 0 || type !in legend.indices || modifiers < 0) return null
        line += deltaLine
        character = (if (deltaLine == 0) character else 0) + deltaCharacter
        if (line >= document.lineCount) return null
        val start = document.getLineStartOffset(line.toInt()).toLong() + character
        val end = start + length
        if (end > document.getLineEndOffset(line.toInt())) return null
        val key = XcssColors.semantic[legend[type]] ?: continue
        result.add(XcssSemanticRange(start.toInt(), end.toInt(), key))
    }
    return result
}

/** All state and markup changes are confined to the EDT; requests run off it. */
@Service(Service.Level.PROJECT)
internal class XcssSemanticHighlighting(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private class Entry(val document: Document, val file: VirtualFile, val highlights: XcssSemanticHighlightSet) {
        var revision = 0L
        var job: Job? = null
        var failureReported = false
    }
    private val entries = mutableMapOf<Document, Entry>()
    private var session = 0L
    private var running = false
    private var disposed = false
    private var legend = XcssColors.semantic.keys.toList()
    internal var tokenSource: suspend (VirtualFile, String) -> SemanticTokens? = ::serverTokens

    init {
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                onEdt { entries[event.document]?.let(::schedule) }
            }
        }, this)
        project.messageBus.connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileOpened(source: FileEditorManager, file: VirtualFile) = refresh()
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                onEdt { reconcile() }
            }
        })
    }

    private fun onEdt(action: () -> Unit) {
        scope.launch(Dispatchers.EDT) { if (!disposed && !project.isDisposed) action() }
    }

    private fun supported(file: VirtualFile) = file.extension == "xcss" ||
        file.extension in typescriptExtensions && isProjectSource(project, file)

    private fun reconcile() {
        val open = if (project.service<CrossBreezeSettings>().state.enabled)
            FileEditorManager.getInstance(project).openFiles.filter(::supported).toSet() else emptySet()
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.file !in open) {
                entry.job?.cancel()
                entry.highlights.dispose()
                iterator.remove()
            }
        }
        for (file in open) {
            val document = FileDocumentManager.getInstance().getDocument(file) ?: continue
            entries.getOrPut(document) { Entry(document, file, XcssSemanticHighlightSet(project, document)) }
        }
    }

    fun refresh() = onEdt {
        reconcile()
        entries.values.forEach(::schedule)
    }

    fun serverInitialized(result: InitializeResult) = onEdt {
        session++
        legend = result.capabilities.semanticTokensProvider?.legend?.tokenTypes ?: XcssColors.semantic.keys.toList()
        running = true
        reconcile()
        LOG.info("Semantic highlighting initialized for ${project.name}: ${entries.size} open documents")
        entries.values.forEach(::schedule)
    }

    fun serverStopped() = onEdt {
        session++
        running = false
        entries.values.forEach { it.job?.cancel() }
        // Keep colors during a restart, but remove them when explicitly disabled.
        reconcile()
    }

    private fun schedule(entry: Entry) {
        entry.revision++
        entry.job?.cancel()
        if (!running) return
        val revision = entry.revision
        val requestSession = session
        entry.job = scope.launch(Dispatchers.EDT) {
            var retryDelay = 150L
            while (true) {
                delay(retryDelay)
                if (!current(entry, revision, requestSession)) return@launch
                val stamp = entry.document.modificationStamp
                val text = entry.document.text
                val response = try {
                    withContext(Dispatchers.IO) { withTimeout(5_000) { tokenSource(entry.file, text) } }
                } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                    null
                } catch (error: CancellationException) {
                    // A cancelled server future need not mean our editor task was
                    // cancelled. Only edits, closing and shutdown cancel this job.
                    currentCoroutineContext().ensureActive()
                    null
                } catch (error: Exception) {
                    if (!entry.failureReported) {
                        if (error is org.eclipse.lsp4j.jsonrpc.ResponseErrorException &&
                            error.responseError.code in setOf(-32800, -32801)) {
                            LOG.debug("Retrying changed semantic snapshot for ${entry.file.path}", error)
                        } else {
                            LOG.warn("Cannot refresh semantic highlighting for ${entry.file.path}", error)
                        }
                        entry.failureReported = true
                    }
                    null
                }
                if (!current(entry, revision, requestSession) || entry.document.modificationStamp != stamp) return@launch
                val ranges = response?.data?.let { decodeXcssSemanticTokens(entry.document, it, legend) }
                if (ranges != null) {
                    entry.highlights.apply(ranges)
                    entry.failureReported = false
                    return@launch
                }
                if (!entry.failureReported) {
                    LOG.warn("Semantic highlighting received ${if (response == null) "no response" else "invalid token ranges"} for ${entry.file.path}; retrying")
                    entry.failureReported = true
                }
                // A failed request never means "no tokens". Retry without clearing colors.
                retryDelay = (retryDelay * 2).coerceAtMost(1_000)
            }
        }
    }

    private fun current(entry: Entry, revision: Long, requestSession: Long) =
        !disposed && !project.isDisposed && running && session == requestSession &&
            entry.revision == revision && entries[entry.document] === entry &&
            project.service<CrossBreezeSettings>().state.enabled

    private suspend fun serverTokens(file: VirtualFile, source: String): SemanticTokens? {
        // The real project's source index requires read access. Capture everything
        // touching the VFS here, before entering the LSP executor's background thread.
        val (client, document) = ReadAction.computeBlocking<Pair<com.intellij.platform.lsp.api.LspClient, TextDocumentIdentifier>?, RuntimeException> {
            if (project.isDisposed || !file.isValid) return@computeBlocking null
            val client = LspClientManager.getInstance(project).getClients(CrossBreezeLspIntegrationProvider::class.java)
                .firstOrNull { it.state == LspServerState.Running && it.descriptor.isSupportedFile(file) } ?: return@computeBlocking null
            client to client.getDocumentIdentifier(file)
        } ?: return null
        return client.sendRequest {
            it.textDocumentService.semanticTokensFull(XcssSemanticTokensParams(document, source))
        }
    }

    override fun dispose() {
        disposed = true
        entries.values.forEach { it.job?.cancel(); it.highlights.dispose() }
        entries.clear()
    }

    companion object {
        private val LOG = Logger.getInstance(XcssSemanticHighlighting::class.java)
    }
}
