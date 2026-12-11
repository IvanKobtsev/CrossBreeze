package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.completion.*
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.lookup.LookupElementDecorator
import com.intellij.codeInsight.lookup.AutoCompletionPolicy
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.components.Service
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.patterns.PlatformPatterns.psiElement
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiModificationTracker
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentPositionParams
import java.util.WeakHashMap
import java.util.concurrent.CancellationException

data class XcssCreateClassConfig(val uri: String = "", val text: String? = null)
data class XcssBackgroundDocument(val uri: String, val text: String?)
class XcssCreateClassParams(document: org.eclipse.lsp4j.TextDocumentIdentifier, position: Position, val sourceText: String) :
    TextDocumentPositionParams(document, position)
data class XcssCreateClassCandidate(
    val name: String = "", val sourceText: String = "", val targetUri: String = "",
    val targetText: String = "", val range: Range = Range(),
    val configs: List<XcssCreateClassConfig> = emptyList(),
) {
    fun label() = "Create class '$name' in ${targetUri.substringAfterLast('/')}"
}

internal fun interface XcssCreateClassSource {
    fun candidate(file: PsiFile, editor: Editor, offset: Int): XcssCreateClassCandidate?
}

/** Closed editors are outside normal LSP document synchronization. Keep only
 * files changed by this action synchronized, including their Undo/Redo edits. */
@Service(Service.Level.PROJECT)
internal class XcssBackgroundDocuments(private val project: Project) : Disposable {
    private val tracked = WeakHashMap<Document, VirtualFile>()
    init {
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = synchronized(tracked) { tracked[event.document] } ?: return
                send(file, event.document.text)
            }
        }, this)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(FileDocumentManagerListener.TOPIC, object : FileDocumentManagerListener {
            override fun afterDocumentSaved(document: Document) {
                val file = synchronized(tracked) { tracked[document] } ?: return
                send(file, null)
            }
            override fun fileContentReloaded(file: VirtualFile, document: Document) {
                if (synchronized(tracked) { tracked.containsKey(document) }) send(file, null)
            }
            override fun unsavedDocumentDropped(document: Document) {
                val file = synchronized(tracked) { tracked[document] } ?: return
                send(file, null)
            }
        })
    }
    fun track(document: Document, file: VirtualFile) { synchronized(tracked) { tracked[document] = file } }
    private fun send(file: VirtualFile, text: String?) {
        if (project.isDisposed || !project.service<CrossBreezeSettings>().state.enabled || !file.isValid) return
        for (client in LspClientManager.getInstance(project).getClients(CrossBreezeLspIntegrationProvider::class.java)
            .filter { it.state == LspServerState.Running && it.descriptor.isSupportedFile(file) }) {
            val params = XcssBackgroundDocument(client.getDocumentIdentifier(file).uri, text)
            client.sendNotification { (it as CrossBreezeLanguageServer).backgroundDocument(params) }
        }
    }
    fun synchronizeUnsaved() {
        val documents = synchronized(tracked) { tracked.entries.map { it.key to it.value } }
        for ((document, file) in documents) {
            if (FileDocumentManager.getInstance().isDocumentUnsaved(document)) send(file, document.text)
        }
    }
    override fun dispose() { synchronized(tracked) { tracked.clear() } }
}

/** Intentions can be queried on the UI thread. Warm their cache asynchronously. */
internal class XcssLspCreateClassSource : XcssCreateClassSource {
    private data class Cached(val stamp: Long, val offset: Int, val revision: Long, val time: Long, val value: XcssCreateClassCandidate?)
    private val cache = WeakHashMap<Document, Cached>()
    private val pending = WeakHashMap<Document, Long>()

    override fun candidate(file: PsiFile, editor: Editor, offset: Int): XcssCreateClassCandidate? {
        val project = file.project
        if (!project.service<CrossBreezeSettings>().state.enabled || file.virtualFile?.extension !in setOf("ts", "tsx", "mts", "cts")) return null
        val document = editor.document
        if (offset !in 0..document.textLength) return null
        // Avoid requests at unrelated sites, especially during ordinary typing.
        var memberEnd = offset
        val text = document.charsSequence
        while (memberEnd < text.length && (text[memberEnd].isLetterOrDigit() || text[memberEnd] in "_$")) memberEnd++
        val before = text.subSequence(0, memberEnd)
        if (!Regex("""[\w$]+\s*\.\s*[A-Za-z][A-Za-z0-9]*$""").containsMatchIn(before)) return null
        val stamp = document.modificationStamp
        val revision = PsiModificationTracker.getInstance(project).modificationCount
        synchronized(cache) {
            cache[document]?.takeIf { it.stamp == stamp && it.offset == offset && it.revision == revision && System.nanoTime() - it.time < 500_000_000L }?.let { return it.value }
        }
        val virtualFile = file.virtualFile ?: return null
        val client = LspClientManager.getInstance(project).getClients(CrossBreezeLspIntegrationProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running && it.descriptor.isSupportedFile(virtualFile) } ?: return null
        val line = document.getLineNumber(offset)
        val params = XcssCreateClassParams(client.getDocumentIdentifier(virtualFile), Position(line, offset - document.getLineStartOffset(line)), document.text)
        fun request(): XcssCreateClassCandidate? = try {
            ReadAction.computeBlocking<Unit, RuntimeException> { project.service<XcssBackgroundDocuments>().synchronizeUnsaved() }
            val value = client.sendRequestSync(3000) { (it as CrossBreezeLanguageServer).createClassCandidate(params) }
            val valid = ReadAction.computeBlocking<XcssCreateClassCandidate?, RuntimeException> {
                value?.takeIf { document.modificationStamp == stamp && it.sourceText == document.text }
            }
            synchronized(cache) { cache[document] = Cached(stamp, offset, revision, System.nanoTime(), valid) }
            valid
        } catch (error: ProcessCanceledException) { throw error }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { null }
        if (!ApplicationManager.getApplication().isDispatchThread) return request()
        synchronized(cache) {
            if (pending[document] == stamp) return null
            pending[document] = stamp
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                request()
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed && file.isValid && document.modificationStamp == stamp) DaemonCodeAnalyzer.getInstance(project).restart(file, "XCSS class creation candidate")
                }
            } finally { synchronized(cache) { if (pending[document] == stamp) pending.remove(document) } }
        }
        return null
    }
}

internal object XcssClassCreation {
    /** Documents use LF internally; FileDocumentManager preserves the file separator on save. */
    private fun normalized(text: String) = text.replace("\r\n", "\n")
    fun apply(project: Project, editor: Editor, candidate: XcssCreateClassCandidate): Boolean {
        if (project.isDisposed || editor.isDisposed || !project.service<CrossBreezeSettings>().state.enabled || editor.document.text != candidate.sourceText) return false
        val manager = FileDocumentManager.getInstance()
        val target = VirtualFileManager.getInstance().findFileByUrl(candidate.targetUri) ?: return false
        if (!target.isValid || !target.isWritable || target.isDirectory || target.extension != "xcss") return false
        val document = manager.getDocument(target) ?: return false
        if (document.text != normalized(candidate.targetText)) return false
        for (config in candidate.configs) {
            val file = VirtualFileManager.getInstance().findFileByUrl(config.uri)
            val text = file?.let { manager.getDocument(it)?.text } ?: file?.let { String(it.contentsToByteArray(), it.charset) }
            if (text != config.text?.let(::normalized)) return false
        }
        val text = document.text
        val separator = when { text.isEmpty() || text.endsWith("\n\n") -> ""; text.endsWith('\n') -> "\n"; else -> "\n\n" }
        WriteCommandAction.runWriteCommandAction(project, "Create XCSS class '${candidate.name}'", null, Runnable {
            // Associate the background-file edit with Undo in the source editor.
            CommandProcessor.getInstance().markCurrentCommandAsGlobal(project)
            project.service<XcssBackgroundDocuments>().track(document, target)
            document.insertString(document.textLength, "$separator.${candidate.name} {\n}\n")
            PsiDocumentManager.getInstance(project).commitDocument(document)
        })
        return true
    }

    fun invoke(file: PsiFile, editor: Editor) {
        val project = file.project
        val stamp = editor.document.modificationStamp
        val offset = editor.caretModel.offset
        val modality = ModalityState.current()
        ApplicationManager.getApplication().executeOnPooledThread {
            val candidate = ReadAction.computeBlocking<XcssCreateClassCandidate?, RuntimeException> {
                if (project.isDisposed || !file.isValid || editor.isDisposed) null
                else project.service<XcssCreateClassSource>().candidate(file, editor, offset)
            } ?: return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater({
                if (!project.isDisposed && !editor.isDisposed && editor.document.modificationStamp == stamp) apply(project, editor, candidate)
            }, modality)
        }
    }
}

class XcssCreateClassIntention : IntentionAction {
    private var label = "Create XCSS class"
    override fun getText() = label
    override fun getFamilyName() = "Create XCSS class"
    override fun startInWriteAction() = false
    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
        if (editor == null || file == null) return false
        val candidate = project.service<XcssCreateClassSource>().candidate(file, editor, editor.caretModel.offset) ?: return false
        label = candidate.label()
        return true
    }
    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (editor != null && file != null) XcssClassCreation.invoke(file, editor)
    }
}

class XcssCreateClassCompletionContributor : CompletionContributor() {
    init {
        extend(CompletionType.BASIC, psiElement(), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(parameters: CompletionParameters, context: com.intellij.util.ProcessingContext, result: CompletionResultSet) {
                val file = parameters.originalFile
                val editor = parameters.editor
                if (!file.project.service<CrossBreezeSettings>().state.enabled) return
                // Requery while typing from an empty dot access, even before a
                // creation item exists. Ordinary exported members still complete normally.
                val prefix = editor.document.charsSequence.subSequence(0, parameters.offset)
                val receiver = Regex("""([A-Za-z_$][\w$]*)\s*\.\s*[A-Za-z0-9]*$""").find(prefix)?.groupValues?.get(1)
                if (receiver != null && Regex("""\bimport\s+${Regex.escape(receiver)}\s*(?:,\s*\{[^}]*}\s*)?from\s*["'][^"']+\.xcss["']""")
                        .containsMatchIn(editor.document.charsSequence)) result.restartCompletionOnAnyPrefixChange()
                val candidate = file.project.service<XcssCreateClassSource>().candidate(file, editor, parameters.offset) ?: return
                result.restartCompletionOnAnyPrefixChange()
                // Preserve matching items from every other contributor. Creation
                // is a fallback only after those contributors have finished.
                var hasOtherSuggestions = false
                result.runRemainingContributors(parameters) { completion ->
                    hasOtherSuggestions = true
                    result.passResult(completion)
                }
                if (hasOtherSuggestions) return
                val document = editor.document
                val start = document.getLineStartOffset(candidate.range.start.line) + candidate.range.start.character
                val end = document.getLineStartOffset(candidate.range.end.line) + candidate.range.end.character
                if (start !in 0..parameters.offset || end !in parameters.offset..document.textLength) return
                val selection = editor.selectionModel
                val selected = selection.hasSelection()
                val selectionStart = selection.selectionStart
                val selectionEnd = selection.selectionEnd
                if (selected && (selectionStart < start || selectionEnd > end)) return
                val member = document.createRangeMarker(start, end).apply { isGreedyToLeft = true; isGreedyToRight = true }
                val caret = parameters.offset
                val item = LookupElementBuilder.create(candidate.name).withPresentableText(candidate.label()).withIcon(XcssIcons.File)
                    .withInsertHandler { insertion, _ ->
                        insertion.setAddCompletionChar(false)
                        if (member.isValid) {
                            insertion.document.replaceString(member.startOffset, member.endOffset, candidate.name)
                            insertion.editor.caretModel.moveToOffset(caret)
                            if (selected) insertion.editor.selectionModel.setSelection(selectionStart, selectionEnd)
                            insertion.tailOffset = caret
                            // Only the completion framework's temporary replacement may have changed the source.
                            if (insertion.document.text == candidate.sourceText) XcssClassCreation.apply(file.project, editor, candidate)
                        }
                        member.dispose()
                    }
                // This action changes the stylesheet even when its lookup string
                // exactly matches the prefix. Keep it visible as the sole item.
                val action = object : LookupElementDecorator<LookupElementBuilder>(item) {
                    override fun isWorthShowingInAutoPopup() = true
                }
                result.addElement(AutoCompletionPolicy.NEVER_AUTOCOMPLETE.applyPolicy(action))
            }
        })
    }
}
