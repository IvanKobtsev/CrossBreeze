package dev.crossbreeze.jetbrains

import com.intellij.ide.actions.CreateFileFromTemplateAction
import com.intellij.ide.actions.CreateFileFromTemplateDialog
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDirectory

class NewXcssFileAction : CreateFileFromTemplateAction(
    "XCSS File", "Create a new XCSS module", XcssFileType.INSTANCE.icon
) {
    override fun buildDialog(project: Project, directory: PsiDirectory, builder: CreateFileFromTemplateDialog.Builder) {
        builder.setTitle("New XCSS File")
            .addKind("XCSS File", XcssFileType.INSTANCE.icon, "XCSS File")
    }

    override fun getActionName(directory: PsiDirectory?, newName: String, templateName: String?) = "Create XCSS File"
}
