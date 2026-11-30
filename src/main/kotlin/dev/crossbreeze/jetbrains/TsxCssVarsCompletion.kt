package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.completion.*
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportSpecifierAlias
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.openapi.components.service
import com.intellij.patterns.PlatformPatterns.psiElement
import com.intellij.psi.util.PsiTreeUtil

internal object TsxCssVarsCompletionContext {
    fun at(parameters: CompletionParameters): XcssCompletionContext? {
        if (parameters.originalFile.virtualFile?.extension != "tsx") return null
        val access = PsiTreeUtil.getParentOfType(parameters.position, JSReferenceExpression::class.java, false) ?: return null
        val receiver = access.qualifier as? JSReferenceExpression ?: return null
        if (receiver.qualifier != null) return null
        val target = receiver.resolve()
        val specifier = when (target) {
            is ES6ImportSpecifier -> target
            is ES6ImportSpecifierAlias -> target.findSpecifierElement() as? ES6ImportSpecifier
            else -> null
        } ?: return null
        val declaration = specifier.declaration ?: return null
        if (specifier.referenceName != "cssVars" || !declaration.fromClause?.referenceText.orEmpty().trim('\'', '"').endsWith(".xcss")) return null
        val text = parameters.editor.document.charsSequence
        var start = parameters.offset
        while (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] in "_$" || text[start - 1].code >= 128)) start--
        if (start < receiver.textRange.endOffset) return null
        return XcssCompletionContext(start, text.subSequence(start, parameters.offset).toString(), XcssCompletionKind.TYPESCRIPT_MEMBER)
    }
}

/** Import resolution keeps ordinary TypeScript members on the IDE's completion path. */
class TsxCssVarsCompletionContributor : CompletionContributor() {
    init {
        extend(CompletionType.BASIC, psiElement(), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(parameters: CompletionParameters, context: com.intellij.util.ProcessingContext, result: CompletionResultSet) {
                if (!parameters.originalFile.project.service<CrossBreezeSettings>().state.enabled) return
                val completion = TsxCssVarsCompletionContext.at(parameters) ?: return
                val items = parameters.originalFile.project.service<XcssCompletionSource>().candidates(parameters)
                if (items.isEmpty()) return
                addXcssCompletionItems(parameters, result, completion, items)
            }
        })
    }

    override fun handleAutoCompletionPossibility(context: AutoCompletionContext): AutoCompletionDecision? =
        if (context.items.any { it.getUserData(XCSS_COMPLETION_ITEM) == true }) AutoCompletionDecision.SHOW_LOOKUP
        else super.handleAutoCompletionPossibility(context)
}
