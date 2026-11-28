package dev.crossbreeze.jetbrains

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.platform.lsp.api.LspClientManager

class CrossBreezeRestartAction : AnAction() {
    override fun actionPerformed(event: AnActionEvent) { event.project?.let(::restart) }
    companion object {
        internal fun restart(project: Project) {
            project.service<CrossBreezeRuntime>().reset()
            LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded(CrossBreezeLspIntegrationProvider::class.java)
        }
    }
}
