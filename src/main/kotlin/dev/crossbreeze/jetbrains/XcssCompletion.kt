package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.completion.*
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.lookup.LookupElementWeigher
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.components.service
import com.intellij.patterns.PlatformPatterns.psiElement
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Position
import java.util.concurrent.CancellationException

internal data class XcssCompletionContext(val start: Int, val prefix: String, val callable: Boolean) {
    companion object {
        private fun name(c: Char) = c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c.code >= 128

        fun at(text: CharSequence, offset: Int): XcssCompletionContext? {
            if (offset !in 0..text.length) return null
            var start = offset
            while (start > 0 && name(text[start - 1])) start--
            val callable = start >= 2 && text.subSequence(start - 2, start).toString() == "@:"
            val sigil = if (callable) start - 2 else start - 1
            if (sigil < 0 || text[sigil] != '@') return null
            // Scan lexical structure only; callable visibility remains the server's job.
            var i = 0
            var previous = ' '
            var rawPending = false
            val braces = mutableListOf<Boolean>()
            val parens = mutableListOf<Boolean>()
            while (i < sigil) {
                val c = text[i]
                if (c == '/' && i + 1 < text.length && text[i + 1] in "/*") {
                    val block = text[i + 1] == '*'
                    i += 2
                    while (i < sigil && if (block) !(text[i] == '*' && i + 1 < text.length && text[i + 1] == '/') else text[i] != '\n') i++
                    if (i >= sigil) return null
                    if (block) i += 2
                    continue
                }
                if (c == '\'' || c == '"') {
                    val quote = c
                    i++
                    while (i < sigil && text[i] != quote) { if (text[i] == '\\') i++; i++ }
                    if (i >= sigil) return null
                    i++
                    previous = quote
                    continue
                }
                if (c == '@' && text.subSequence(i, minOf(i + 4, text.length)).toString() == "@raw" &&
                    (i + 4 == text.length || !name(text[i + 4]))) rawPending = true
                when (c) {
                    '{' -> { braces.add(rawPending || braces.lastOrNull() == true); rawPending = false }
                    '}' -> { if (braces.isNotEmpty()) braces.removeAt(braces.lastIndex) }
                    ';' -> rawPending = false
                    '(' -> {
                        var begin = i
                        while (begin > 0 && text[begin - 1].isWhitespace()) begin--
                        val end = begin
                        while (begin > 0 && name(text[begin - 1])) begin--
                        parens.add(text.subSequence(begin, end).toString().equals("url", true) || parens.lastOrNull() == true)
                    }
                    ')' -> if (parens.isNotEmpty()) parens.removeAt(parens.lastIndex)
                }
                if (!c.isWhitespace()) previous = c
                i++
            }
            if (braces.lastOrNull() == true || parens.lastOrNull() == true) return null
            if (!callable && (parens.isNotEmpty() || previous !in " {};")) return null
            return XcssCompletionContext(start, text.subSequence(start, offset).toString(), callable)
        }
    }
}

/** Matching and ranking run in the IDE, including prefix changes in an open lookup. */
internal object XcssFuzzy {
    data class Rank(val category: Int, val gaps: Int, val name: String) : Comparable<Rank> {
        override fun compareTo(other: Rank) = compareValuesBy(this, other, Rank::category, Rank::gaps, Rank::name)
    }
    fun rank(prefix: String, candidate: String): Rank? {
        val qualifier = prefix.substringBeforeLast('.', "")
        if (qualifier.isNotEmpty() && !candidate.startsWith("$qualifier.")) return null
        val query = prefix.substringAfterLast('.').lowercase()
        val name = candidate.substringAfterLast('.').lowercase()
        val category = when {
            name == query -> 0
            name.startsWith(query) -> 1
            name.contains(query) -> 2
            else -> 3
        }
        var gaps = if (query.isEmpty()) 0 else Int.MAX_VALUE
        for (start in name.indices.filter { query.isNotEmpty() && name[it] == query[0] }) {
            var cursor = start
            for (c in query) {
                val index = name.indexOf(c, cursor)
                if (index < 0) { cursor = -1; break }
                cursor = index + 1
            }
            if (cursor >= 0) gaps = minOf(gaps, cursor - start - query.length)
        }
        if (gaps == Int.MAX_VALUE) return null
        return Rank(category, gaps, candidate.lowercase())
    }
}

internal class XcssPrefixMatcher(prefix: String) : PrefixMatcher(prefix) {
    override fun prefixMatches(name: String) = XcssFuzzy.rank(prefix, name) != null
    override fun cloneWithPrefix(prefix: String) = XcssPrefixMatcher(prefix)
}

class XcssCompletionContributor : CompletionContributor() {
    init {
        extend(CompletionType.BASIC, psiElement().withLanguage(XcssLanguage), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(parameters: CompletionParameters, context: com.intellij.util.ProcessingContext, result: CompletionResultSet) {
                val editor = parameters.editor
                val completion = XcssCompletionContext.at(editor.document.charsSequence, parameters.offset) ?: return
                if (!parameters.originalFile.project.getService(CrossBreezeSettings::class.java).state.enabled) return
                val items = if (completion.callable) parameters.originalFile.project.service<XcssCallableCompletionSource>().names(parameters) else XcssAtRules.names
                val matcher = XcssPrefixMatcher(completion.prefix)
                val sorted = result.withPrefixMatcher(matcher).withRelevanceSorter(
                    CompletionSorter.emptySorter().weigh(object : LookupElementWeigher("xcssFuzzy", false, true) {
                        override fun weigh(element: LookupElement): Comparable<*> =
                            XcssFuzzy.rank(editor.document.charsSequence.subSequence(
                                completion.start.coerceAtMost(editor.document.textLength),
                                editor.caretModel.offset.coerceIn(completion.start.coerceAtMost(editor.document.textLength), editor.document.textLength)
                            ).toString(), element.lookupString)
                                ?: XcssFuzzy.Rank(Int.MAX_VALUE, 0, element.lookupString)
                    })
                )
                for (name in items.distinct()) {
                    sorted.addElement(LookupElementBuilder.create(name).withIcon(XcssIcons.File).withInsertHandler { insertion, _ ->
                        // The lookup replaces the prefix. Remove only the old name's suffix.
                        val text = insertion.document.charsSequence
                        var end = insertion.tailOffset
                        while (end < text.length && (text[end].isLetterOrDigit() || text[end] in "_-." || text[end].code >= 128)) end++
                        insertion.document.deleteString(insertion.tailOffset, end)
                        insertion.setAddCompletionChar(false)
                    })
                }
                result.stopHere()
            }
        })
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun invokeAutoPopup(position: com.intellij.psi.PsiElement, typeChar: Char) =
        typeChar in "@:." || super.invokeAutoPopup(position, typeChar)

    override fun handleAutoCompletionPossibility(context: AutoCompletionContext): AutoCompletionDecision = AutoCompletionDecision.SHOW_LOOKUP
}

internal fun interface XcssCallableCompletionSource {
    fun names(parameters: CompletionParameters): List<String>
}

/** Registered by interface so tests can substitute transport without opening the implementation. */
internal class XcssLspCallableCompletionSource : XcssCallableCompletionSource {
    override fun names(parameters: CompletionParameters): List<String> {
        val file = parameters.originalFile.virtualFile ?: return emptyList()
        val client = LspClientManager.getInstance(parameters.originalFile.project).getClients(CrossBreezeLspIntegrationProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running && it.descriptor.isSupportedFile(file) } ?: return emptyList()
        val document = parameters.editor.document
        val stamp = document.modificationStamp
        // Ask at the beginning of the name, also obtaining complete function lists
        // from older servers that still apply prefix filtering.
        val offset = XcssCompletionContext.at(document.charsSequence, parameters.offset)?.start ?: return emptyList()
        val line = document.getLineNumber(offset)
        val params = CompletionParams(client.getDocumentIdentifier(file), Position(line, offset - document.getLineStartOffset(line)))
        return try {
            val response = client.sendRequestSync(3000) { it.textDocumentService.completion(params) } ?: return emptyList()
            if (stamp != document.modificationStamp) return emptyList()
            (if (response.isLeft) response.left else response.right.items).map { it.label }
        } catch (error: ProcessCanceledException) { throw error }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { emptyList() }
    }

}
