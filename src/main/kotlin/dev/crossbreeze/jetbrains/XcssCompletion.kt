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
import org.eclipse.lsp4j.CompletionItemKind
import java.util.concurrent.CancellationException

internal enum class XcssCompletionKind { AT_RULE, CALLABLE, REFERENCE, TYPESCRIPT_MEMBER, IMPORTANT }

internal data class XcssCompletionContext(val start: Int, val prefix: String, val kind: XcssCompletionKind) {
    companion object {
        private fun name(c: Char) = c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c.code >= 128

        fun at(text: CharSequence, offset: Int): XcssCompletionContext? =
            important(text, offset) ?: atRuleOrCallable(text, offset) ?: reference(text, offset)

        private fun important(text: CharSequence, offset: Int): XcssCompletionContext? {
            if (offset !in 0..text.length) return null
            var start = offset
            while (start > 0 && name(text[start - 1])) start--
            var bang = start - 1
            while (bang >= 0 && text[bang].isWhitespace()) bang--
            if (bang < 0 || text[bang] != '!') return null
            val lexer = XcssLexer()
            lexer.start(text)
            val opaque = mutableListOf<Boolean>()
            val declaration = mutableListOf<Pair<com.intellij.psi.tree.IElementType, String>>()
            var pendingOpaque = false
            var depth = 0
            while (lexer.tokenType != null) {
                val type = lexer.tokenType!!
                val token = text.subSequence(lexer.tokenStart, lexer.tokenEnd).toString()
                if (lexer.tokenStart <= bang && bang < lexer.tokenEnd &&
                    type in listOf(XcssTokens.STRING, XcssTokens.COMMENT, XcssTokens.LINE_COMMENT)) return null
                if (lexer.tokenStart >= bang) break
                if (type !in listOf(com.intellij.psi.TokenType.WHITE_SPACE, XcssTokens.COMMENT, XcssTokens.LINE_COMMENT)) {
                    when (token) {
                        "@raw", "@vars" -> pendingOpaque = true
                        "{" -> { opaque.add(pendingOpaque || opaque.lastOrNull() == true); pendingOpaque = false; declaration.clear(); depth = 0 }
                        "}" -> { if (opaque.isNotEmpty()) opaque.removeAt(opaque.lastIndex); declaration.clear(); depth = 0 }
                        ";" -> { declaration.clear(); pendingOpaque = false }
                        "(", "[" -> { depth++; declaration.add(type to token) }
                        ")", "]" -> { depth--; declaration.add(type to token) }
                        else -> declaration.add(type to token)
                    }
                }
                lexer.advance()
            }
            if (opaque.isEmpty() || opaque.last() || depth != 0 || declaration.size < 3 ||
                declaration[0].first !in listOf(XcssTokens.PROPERTY, XcssTokens.VARIABLE) || declaration[1].second != ":" ||
                declaration.any { it.first == XcssTokens.IMPORTANT || it.second == "!" }) return null
            return XcssCompletionContext(start, text.subSequence(start, offset).toString(), XcssCompletionKind.IMPORTANT)
        }

        private fun atRuleOrCallable(text: CharSequence, offset: Int): XcssCompletionContext? {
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
            return XcssCompletionContext(start, text.subSequence(start, offset).toString(), if (callable) XcssCompletionKind.CALLABLE else XcssCompletionKind.AT_RULE)
        }

        /** Only identify reference-shaped input; the engine decides whether it is a value and visible. */
        private fun reference(text: CharSequence, offset: Int): XcssCompletionContext? {
            if (offset !in 0..text.length) return null
            val lexer = XcssLexer()
            lexer.start(text)
            data class Frame(val name: String, var occupied: Boolean = false)
            val frames = mutableListOf<Frame>()
            val raw = mutableListOf<Boolean>()
            var rawPending = false
            var previous = ""
            var previousEnd = -1
            var start = offset
            var explicit = false
            while (lexer.tokenType != null) {
                val type = lexer.tokenType
                val begin = lexer.tokenStart
                val end = lexer.tokenEnd
                val token = text.subSequence(begin, end).toString()
                if (begin <= offset && offset < end && type in listOf(XcssTokens.COMMENT, XcssTokens.LINE_COMMENT, XcssTokens.STRING)) return null
                val identifier = type in listOf(XcssTokens.VARIABLE, XcssTokens.PARAMETER, XcssTokens.IDENTIFIER, XcssTokens.PROPERTY)
                if (identifier && begin <= offset && offset <= end) {
                    start = begin
                    explicit = token.startsWith('$') && offset > begin || token.startsWith("--") && offset >= begin + 2
                    break
                }
                if (begin >= offset) break
                if (type !in listOf(com.intellij.psi.TokenType.WHITE_SPACE, XcssTokens.COMMENT, XcssTokens.LINE_COMMENT)) {
                    when (token) {
                        "@raw" -> rawPending = true
                        "{" -> { raw.add(rawPending || raw.lastOrNull() == true); rawPending = false; frames.clear() }
                        "}" -> { if (raw.isNotEmpty()) raw.removeAt(raw.lastIndex); frames.clear() }
                        ";" -> { rawPending = false; frames.clear() }
                        "(", "[" -> {
                            frames.lastOrNull()?.occupied = true
                            frames.add(Frame(if (previousEnd == begin) previous else ""))
                        }
                        ")", "]" -> if (frames.isNotEmpty()) frames.removeAt(frames.lastIndex)
                        else -> frames.lastOrNull()?.occupied = true
                    }
                    previous = token
                    previousEnd = end
                }
                lexer.advance()
            }
            if (raw.lastOrNull() == true || frames.any { it.name.equals("url", true) || it.name.equals("selector", true) }) return null
            val varArgument = frames.lastOrNull()?.let { it.name.equals("var", true) && !it.occupied } == true
            if (!explicit && !varArgument) return null
            return XcssCompletionContext(start, text.subSequence(start, offset).toString(), XcssCompletionKind.REFERENCE)
        }
    }
}

/** Matching and ranking run in the IDE, including prefix changes in an open lookup. */
internal object XcssFuzzy {
    data class Rank(val category: Int, val gaps: Int, val name: String) : Comparable<Rank> {
        override fun compareTo(other: Rank) = compareValuesBy(this, other, Rank::category, Rank::gaps, Rank::name)
    }
    fun rank(prefix: String, candidate: String, qualified: Boolean = true): Rank? {
        val qualifier = if (qualified) prefix.substringBeforeLast('.', "") else ""
        if (qualifier.isNotEmpty() && !candidate.startsWith("$qualifier.")) return null
        val query = (if (qualified) prefix.substringAfterLast('.') else decode(prefix).removePrefix("--").removePrefix("$")).lowercase()
        val name = (if (qualified) candidate.substringAfterLast('.') else candidate.removePrefix("--").removePrefix("$")).lowercase()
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

    private fun decode(text: String) = Regex("\\\\([0-9a-fA-F]{1,6}\\s?|.)").replace(text) {
        val escaped = it.groupValues[1]
        val code = escaped.trimEnd().toIntOrNull(16)
        if (code != null) String(Character.toChars(if (code == 0 || code > 0x10ffff || code in 0xd800..0xdfff) 0xfffd else code)) else escaped
    }
}

internal class XcssPrefixMatcher(prefix: String, private val qualified: Boolean = true) : PrefixMatcher(prefix) {
    override fun prefixMatches(name: String) = XcssFuzzy.rank(prefix, name, qualified) != null
    override fun cloneWithPrefix(prefix: String) = XcssPrefixMatcher(prefix, qualified)
}

class XcssCompletionContributor : CompletionContributor() {
    init {
        extend(CompletionType.BASIC, psiElement().withLanguage(XcssLanguage), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(parameters: CompletionParameters, context: com.intellij.util.ProcessingContext, result: CompletionResultSet) {
                val editor = parameters.editor
                val completion = XcssCompletionContext.at(editor.document.charsSequence, parameters.offset) ?: return
                if (!parameters.originalFile.project.getService(CrossBreezeSettings::class.java).state.enabled) return
                val document = editor.document
                val items = if (completion.kind in listOf(XcssCompletionKind.AT_RULE, XcssCompletionKind.IMPORTANT)) {
                    var end = parameters.offset
                    while (end < document.textLength && (document.charsSequence[end].isLetterOrDigit() || document.charsSequence[end] in "_-." || document.charsSequence[end].code >= 128)) end++
                    val names = if (completion.kind == XcssCompletionKind.IMPORTANT) listOf("important") else XcssAtRules.names
                    names.map { name -> XcssCompletionCandidate(name, null, completion.start, end, name) }
                } else parameters.originalFile.project.service<XcssCompletionSource>().candidates(parameters)
                addXcssCompletionItems(parameters, result, completion, items)
            }
        })
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun invokeAutoPopup(position: com.intellij.psi.PsiElement, typeChar: Char): Boolean {
        if (typeChar in "@:.$!") return true
        if (typeChar == '-' || typeChar == '(') {
            val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(position.project).selectedTextEditor
            if (editor != null && XcssCompletionContext.at(editor.document.charsSequence, editor.caretModel.offset)?.kind == XcssCompletionKind.REFERENCE) return true
        }
        return super.invokeAutoPopup(position, typeChar)
    }

    override fun handleAutoCompletionPossibility(context: AutoCompletionContext): AutoCompletionDecision = AutoCompletionDecision.SHOW_LOOKUP
}

internal val XCSS_COMPLETION_ITEM = com.intellij.openapi.util.Key.create<Boolean>("crossbreeze.completion")

/** The same lookup and tracked edits are used for stylesheet names and TSX export keys. */
internal fun addXcssCompletionItems(
    parameters: CompletionParameters,
    result: CompletionResultSet,
    completion: XcssCompletionContext,
    items: List<XcssCompletionCandidate>,
) {
    val editor = parameters.editor
    val document = editor.document
    val valid = items.filter { it.start in 0..parameters.offset && it.end in parameters.offset..document.textLength }
    val start = valid.firstOrNull()?.start ?: completion.start
    val qualified = completion.kind != XcssCompletionKind.REFERENCE
    val matcher = XcssPrefixMatcher(document.charsSequence.subSequence(start, parameters.offset).toString(), qualified)
    val sorted = result.withPrefixMatcher(matcher).withRelevanceSorter(
        CompletionSorter.emptySorter().weigh(object : LookupElementWeigher("xcssFuzzy", false, true) {
            override fun weigh(element: LookupElement): Comparable<*> =
                XcssFuzzy.rank(editor.document.charsSequence.subSequence(
                    start.coerceAtMost(editor.document.textLength),
                    editor.caretModel.offset.coerceIn(start.coerceAtMost(editor.document.textLength), editor.document.textLength)
                ).toString(), element.lookupString, qualified)
                    ?: XcssFuzzy.Rank(Int.MAX_VALUE, 0, element.lookupString)
        })
    )
    for (item in valid.distinctBy { it.label }) {
        // The document holds markers weakly; the lookup owns their lifetime.
        val edit = document.createRangeMarker(item.start, item.end).apply { isGreedyToLeft = true; isGreedyToRight = true }
        sorted.addElement(LookupElementBuilder.create(item.label).withIcon(XcssIcons.File).withTypeText(when (item.kind) {
            CompletionItemKind.Constant -> "constant"
            CompletionItemKind.Variable -> if (completion.kind == XcssCompletionKind.REFERENCE && item.label.startsWith('$')) "parameter" else "variable"
            else -> null
        }).withInsertHandler { insertion, _ ->
            if (edit.isValid) {
                val editStart = edit.startOffset
                insertion.document.replaceString(editStart, edit.endOffset, item.newText)
                insertion.tailOffset = editStart + item.newText.length
                insertion.editor.caretModel.moveToOffset(insertion.tailOffset)
            }
            edit.dispose()
            insertion.setAddCompletionChar(false)
        }.also { it.putUserData(XCSS_COMPLETION_ITEM, true) })
    }
    result.stopHere()
}

internal data class XcssCompletionCandidate(val label: String, val kind: CompletionItemKind?, val start: Int, val end: Int, val newText: String)

internal fun interface XcssCompletionSource {
    fun candidates(parameters: CompletionParameters): List<XcssCompletionCandidate>
}

/** Registered by interface so tests can substitute transport without opening the implementation. */
internal class XcssLspCompletionSource : XcssCompletionSource {
    override fun candidates(parameters: CompletionParameters): List<XcssCompletionCandidate> {
        val file = parameters.originalFile.virtualFile ?: return emptyList()
        val client = LspClientManager.getInstance(parameters.originalFile.project).getClients(CrossBreezeLspIntegrationProvider::class.java)
            .firstOrNull { it.state == LspServerState.Running && it.descriptor.isSupportedFile(file) } ?: return emptyList()
        val document = parameters.editor.document
        val stamp = document.modificationStamp
        val offset = parameters.offset
        val line = document.getLineNumber(offset)
        val params = CompletionParams(client.getDocumentIdentifier(file), Position(line, offset - document.getLineStartOffset(line)))
        return try {
            val response = client.sendRequestSync(3000) { it.textDocumentService.completion(params) } ?: return emptyList()
            if (stamp != document.modificationStamp) return emptyList()
            fun offset(position: Position): Int? {
                if (position.line !in 0 until document.lineCount) return null
                val start = document.getLineStartOffset(position.line)
                val end = document.getLineEndOffset(position.line)
                return (start + position.character).takeIf { position.character >= 0 && it <= end }
            }
            (if (response.isLeft) response.left else response.right.items).mapNotNull { item ->
                val edit = item.textEdit?.takeIf { it.isLeft }?.left ?: return@mapNotNull null
                XcssCompletionCandidate(item.label, item.kind, offset(edit.range.start) ?: return@mapNotNull null,
                    offset(edit.range.end) ?: return@mapNotNull null, edit.newText)
            }
        } catch (error: ProcessCanceledException) { throw error }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { emptyList() }
    }

}
