package dev.crossbreeze.jetbrains

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.lang.typescript.tsconfig.TypeScriptConfigService
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.PluginAware
import com.intellij.openapi.extensions.PluginDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.Lsp4jClient
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.platform.lsp.api.LspServerListener
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspSemanticTokensSupport
import com.intellij.platform.lsp.api.customization.LspDocumentColorDisabled
import com.intellij.platform.lsp.api.customization.LspFormattingSupport
import com.intellij.platform.lsp.api.lsWidget.LspClientWidgetItem
import com.intellij.application.options.CodeStyle
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import org.eclipse.lsp4j.ConfigurationItem
import org.eclipse.lsp4j.WorkspaceFolder
import java.nio.file.Files
import java.nio.file.Path

class CrossBreezeLspIntegrationProvider : LspIntegrationProvider, PluginAware {
    private lateinit var pluginRoot: Path
    override fun setPluginDescriptor(pluginDescriptor: PluginDescriptor) { pluginRoot = pluginDescriptor.pluginPath }
    internal fun descriptorFor(project: Project): CrossBreezeDescriptor = project.getUserData(KEY) ?: synchronized(project) {
        project.getUserData(KEY) ?: CrossBreezeDescriptor(project, pluginRoot).also { project.putUserData(KEY, it) }
    }
    override fun fileOpened(project: Project, file: VirtualFile, clientStarter: LspIntegrationProvider.LspClientStarter) {
        if (!project.service<CrossBreezeSettings>().state.enabled) return
        if (file.extension != "xcss" && (file.extension !in typescriptExtensions || !isProjectSource(project, file))) return
        clientStarter.ensureClientStarted(descriptorFor(project))
        project.service<XcssSemanticHighlighting>().refresh()
    }
    override fun createWidgetItem(lspClient: LspClient, currentFile: VirtualFile?): LspClientWidgetItem =
        LspClientWidgetItem(lspClient, currentFile, XcssIcons.File)
    companion object { private val KEY = Key.create<CrossBreezeDescriptor>("CrossBreeze.descriptor") }
}
internal val typescriptExtensions = setOf("ts", "tsx", "mts", "cts")

internal fun isProjectSource(project: Project, file: VirtualFile): Boolean {
    if (file.isDirectory || file.fileSystem.protocol != "file") return false
    val index = ProjectFileIndex.getInstance(project)
    return index.isInContent(file) && !index.isExcluded(file)
}

internal class CrossBreezeDescriptor(project: Project, private val root: Path) : ProjectWideLspClientDescriptor(project, "CrossBreeze") {
    private val semanticHighlighting by lazy { project.service<XcssSemanticHighlighting>() }
    override val lsp4jServerClass = CrossBreezeLanguageServer::class.java
    override fun createLsp4jClient(handler: LspServerNotificationsHandler): Lsp4jClient {
        // Resolve while the project is alive; late server callbacks must not look
        // up a service whose container has already been disposed.
        val highlighting = semanticHighlighting
        return object : Lsp4jClient(object : LspServerNotificationsHandler by handler {
            override fun refreshSemanticTokens(): java.util.concurrent.CompletableFuture<Void> {
                highlighting.refresh()
                return java.util.concurrent.CompletableFuture.completedFuture(null)
            }
        }) {}
    }
    override fun isSupportedFile(file: VirtualFile) = project.service<CrossBreezeSettings>().state.enabled &&
        (file.extension == "xcss" || (file.extension in typescriptExtensions || file.extension == "json") && isProjectSource(project, file))

    override fun getLanguageId(file: VirtualFile) = when (file.extension) {
        "tsx" -> "typescriptreact"
        "ts", "mts", "cts" -> "typescript"
        "json" -> "json"
        else -> "xcss"
    }
    override fun createCommandLine(): GeneralCommandLine {
        val server = nativeServer(root)
        if (!Files.isRegularFile(server)) throw unavailable("The bundled language server is missing. Reinstall CrossBreeze.")
        return GeneralCommandLine(server.toString())
            .withWorkDirectory(project.basePath ?: root.toString())
            .withCharset(Charsets.UTF_8)
    }
    private fun unavailable(message: String): ExecutionException {
        NotificationGroupManager.getInstance().getNotificationGroup("CrossBreeze")
            .createNotification("CrossBreeze could not start", message, NotificationType.WARNING).notify(project)
        return ExecutionException(message)
    }
    override fun createInitializationOptions(): Any = mapOf(
        "aliases" to project.service<CrossBreezeSettings>().aliases(),
        "checkCssProperties" to project.service<CrossBreezeSettings>().state.checkCssProperties,
        "checkCssValues" to project.service<CrossBreezeSettings>().state.checkCssValues,
        "excludedRoots" to ProjectRootManager.getInstance(project).contentSourceRoots.let {
            com.intellij.openapi.module.ModuleManager.getInstance(project).modules.flatMap { module ->
                com.intellij.openapi.roots.ModuleRootManager.getInstance(module).excludeRoots.map { it.path }
            }
        },
    )
    override fun createInitializeParams() = super.createInitializeParams().apply {
        workspaceFolders = ProjectRootManager.getInstance(project).contentRoots.filter { it.fileSystem.protocol == "file" }
            .map { WorkspaceFolder(it.toNioPath().toUri().toString(), it.name) }
    }
    override fun getWorkspaceConfiguration(item: ConfigurationItem): Any? {
        if (item.section == "crossbreeze.typescriptProject") {
            // LSP configuration callbacks have no progress context. The TypeScript
            // config graph may initialize lazily and requires one even off the EDT.
            return com.intellij.openapi.progress.ProgressManager.getInstance().runProcess<String?>({
                ReadAction.computeBlocking<String?, RuntimeException> {
                    val file = item.scopeUri?.let { findFileByUri(it) } ?: return@computeBlocking null
                    if (file.extension !in typescriptExtensions || !isProjectSource(project, file)) return@computeBlocking null
                    val config = project.service<TypeScriptConfigService>().getPreferableOrParentConfig(file)
                    config?.takeUnless { it.isJSConfig }?.configFile?.toNioPath()?.toUri()?.toString()
                }
            }, com.intellij.openapi.progress.EmptyProgressIndicator())
        }
        if (item.section != "crossbreeze.formatting") return null
        return ReadAction.computeBlocking<Any?, RuntimeException> {
            val file = item.scopeUri?.let { findFileByUri(it) } ?: return@computeBlocking null
            if (file.extension != "xcss") return@computeBlocking null
            val settings = CodeStyle.getSettings(project, file)
            val indent = CodeStyle.getIndentOptions(project, file)
            val separator = settings.lineSeparator ?: FileDocumentManager.getInstance().getLineSeparator(file, project)
            mapOf(
                "tabWidth" to if (indent.USE_TAB_CHARACTER) indent.TAB_SIZE else indent.INDENT_SIZE,
                "useTabs" to indent.USE_TAB_CHARACTER,
                "printWidth" to settings.getRightMargin(XcssLanguage),
                "endOfLine" to if (separator == "\r\n") "crlf" else "lf",
            )
        }
    }
    override val lspCustomization = object : LspCustomization() {
        override val diagnosticsCustomizer = XcssDiagnosticsSupport()
        override val completionCustomizer = object : com.intellij.platform.lsp.api.customization.LspCompletionSupport() {
            override fun shouldRunCodeCompletion(parameters: com.intellij.codeInsight.completion.CompletionParameters): Boolean =
                if (parameters.originalFile.language == XcssLanguage)
                    XcssCompletionContext.at(parameters.editor.document.charsSequence, parameters.offset) == null
                else TsxCssVarsCompletionContext.at(parameters) == null
        }
        // Editable ElementColorProvider icons replace the passive LSP inlays.
        override val documentColorCustomizer = LspDocumentColorDisabled
        override val formattingCustomizer = object : LspFormattingSupport() {
            override fun shouldFormatThisFileExclusivelyByServer(file: VirtualFile, ideCanFormatThisFileItself: Boolean, serverExplicitlyWantsToFormatThisFile: Boolean) = file.extension == "xcss"
        }
        override val semanticTokensCustomizer = object : LspSemanticTokensSupport() {
            // Keep the advertised legend, but render tokens ourselves: the platform's
            // workspace refresh clears visible tokens before their replacements arrive.
            override fun shouldAskServerForSemanticTokens(psiFile: com.intellij.psi.PsiFile) = false
            override val tokenTypes = XcssColors.semantic.keys.toList()
            override val tokenModifiers = listOf("declaration")
            override fun getTextAttributesKey(tokenType: String, modifiers: List<String>) = XcssColors.semantic[tokenType]
        }
    }
    override val lspServerListener = object : LspServerListener {
        override fun serverInitialized(params: org.eclipse.lsp4j.InitializeResult) {
            semanticHighlighting.serverInitialized(params)
        }
        override fun serverStopped(shutdownNormally: Boolean) {
            if (project.isDisposed) return
            semanticHighlighting.serverStopped()
            val runtime = project.service<CrossBreezeRuntime>()
            if (!shutdownNormally && runtime.retry()) ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) LspClientManager.getInstance(project).startClientsIfNeeded(CrossBreezeLspIntegrationProvider::class.java)
            }
        }
    }
}
@Service(Service.Level.PROJECT)
class CrossBreezeRuntime {
    private val failures = ArrayDeque<Long>()
    @Synchronized fun retry(): Boolean {
        val now = System.currentTimeMillis()
        while (failures.isNotEmpty() && failures.first() < now - 60_000) failures.removeFirst()
        failures.addLast(now)
        return failures.size <= 3
    }
    @Synchronized fun reset() { failures.clear() }
}
