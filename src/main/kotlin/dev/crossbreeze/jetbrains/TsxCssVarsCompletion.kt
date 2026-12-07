package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.completion.*
import com.intellij.openapi.components.service
import com.intellij.patterns.PlatformPatterns.psiElement

internal object TsxCssVarsCompletionContext {
    fun at(parameters: CompletionParameters): XcssCompletionContext? {
        if (parameters.originalFile.virtualFile?.extension != "tsx") return null
        val text = parameters.editor.document.charsSequence
        // The server resolves the connected default import and supplies only valid aliases.
        if (!Regex("""import\s+[A-Za-z_$][\w$]*\s*(?:,\s*\{[^}]*}\s*)?from\s*["'][^"']+\.xcss["']""")
                .containsMatchIn(text)) return null
        var start = parameters.offset
        while (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] in "_$" || text[start - 1].code >= 128)) start--
        val prefix = text.subSequence(0, start)
        if (!Regex("""<\w+\b[^<>]*\bxVars\s*=\s*\{\{(?:\s*\w+\s*:\s*[^{}]*,)*\s*$""")
                .containsMatchIn(prefix)) return null
        return XcssCompletionContext(start, text.subSequence(start, parameters.offset).toString(), XcssCompletionKind.TYPESCRIPT_MEMBER)
    }
}

/** Supplement native completion only at direct xVars keys. */
class TsxCssVarsCompletionContributor : CompletionContributor() {
    init {
        extend(CompletionType.BASIC, psiElement(), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(parameters: CompletionParameters, context: com.intellij.util.ProcessingContext, result: CompletionResultSet) {
                if (!parameters.originalFile.project.service<CrossBreezeSettings>().state.enabled) return
                val completion = TsxCssVarsCompletionContext.at(parameters) ?: return
                val items = parameters.originalFile.project.service<XcssCompletionSource>().candidates(parameters)
                if (items.isEmpty()) return
                val text = parameters.editor.document.charsSequence
                var end = parameters.offset
                while (end < text.length && (text[end].isLetterOrDigit() || text[end] in "_$" || text[end].code >= 128)) end++
                // At the start of an existing key the engine can return an empty insertion range.
                addXcssCompletionItems(parameters, result, completion, items.map { it.copy(end = maxOf(it.end, end)) })
            }
        })
    }

    override fun handleAutoCompletionPossibility(context: AutoCompletionContext): AutoCompletionDecision? =
        if (context.items.any { it.getUserData(XCSS_COMPLETION_ITEM) == true }) AutoCompletionDecision.SHOW_LOOKUP
        else super.handleAutoCompletionPossibility(context)
}
