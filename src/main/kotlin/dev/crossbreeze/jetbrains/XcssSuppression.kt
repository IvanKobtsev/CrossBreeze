package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInspection.SuppressIntentionAction
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.platform.lsp.api.customization.LspDiagnosticsSupport
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import org.eclipse.lsp4j.Diagnostic

internal class XcssDiagnosticsSupport : LspDiagnosticsSupport() {
    override fun createAnnotation(holder: AnnotationHolder, diagnostic: Diagnostic, textRange: TextRange, quickFixes: List<IntentionAction>) {
        val file = holder.currentAnnotationSession.file
        val code = diagnostic.code?.takeIf { it.isLeft }?.left
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file)
        if (file.language != XcssLanguage || code == null || !Regex("XC-[0-9]{3}").matches(code) || document == null) {
            super.createAnnotation(holder, diagnostic, textRange, quickFixes)
            return
        }
        // The LSP highlighting bridge preserves fixes but drops annotation problem
        // groups, so register the suppression directly as a diagnostic action.
        super.createAnnotation(holder, diagnostic, textRange,
            quickFixes + XcssSuppressAction(code, textRange.startOffset, document.modificationStamp))
    }
}

internal class XcssSuppressAction(private val code: String, private val offset: Int, private val stamp: Long) : SuppressIntentionAction() {
    init { text = "Suppress $code for this line" }
    override fun getFamilyName() = "Suppress XCSS diagnostic"

    override fun isAvailable(project: Project, editor: Editor?, element: PsiElement): Boolean =
        element.containingFile?.language == XcssLanguage && editor != null &&
            editor.document.modificationStamp == stamp && offset in 0..editor.document.textLength

    override fun invoke(project: Project, editor: Editor?, element: PsiElement) {
        if (editor == null || !isAvailable(project, editor, element)) return
        val document = editor.document
        val line = document.getLineNumber(offset)
        val start = document.getLineStartOffset(line)
        // Consecutive ignore comments only affect the next physical line. Extend
        // an existing directive so suppressing another code preserves both.
        if (line > 0) {
            val previousStart = document.getLineStartOffset(line - 1)
            val previousEnd = document.getLineEndOffset(line - 1)
            val previous = document.charsSequence.subSequence(previousStart, previousEnd).toString()
            val directive = Regex("[ \\t]*//[ \\t]*@xcss-ignore\\s+(.+)").matchEntire(previous)
            if (directive != null) {
                if (directive.groupValues[1].split(',').none { it.trim().equals(code, true) }) {
                    document.insertString(previousEnd, ", $code")
                }
                return
            }
        }
        val indent = document.charsSequence.subSequence(start, document.getLineEndOffset(line)).takeWhile { it == ' ' || it == '\t' }
        document.insertString(start, "$indent// @xcss-ignore $code\n")
    }
}
