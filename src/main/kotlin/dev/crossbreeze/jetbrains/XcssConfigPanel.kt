package dev.crossbreeze.jetbrains

import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.JBTextArea
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.UIManager
import javax.swing.event.DocumentEvent as SwingDocumentEvent

internal class XcssConfigPanel(
    private val project: Project,
    private val projectRoot: Path? = project.basePath?.let(Path::of)
        ?: ProjectRootManager.getInstance(project).contentRoots.firstOrNull()?.toNioPath(),
    private val browse: (Path) -> Path? = { directory ->
        FileChooser.chooseFile(FileChooserDescriptorFactory.createSingleFileDescriptor("json"), project,
            LocalFileSystem.getInstance().findFileByNioFile(directory))?.toNioPath()
    },
) : Disposable {
    val component = JPanel(BorderLayout())
    private val selector = JComboBox<Path>().apply {
        name = "configSelector"
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component =
                super.getListCellRendererComponent(list, (value as? Path)?.let(::displayPath), index, selected, focus)
        }
    }
    private val location = JBLabel()
    private val suffix = JBTextField().apply { name = "suffixLength"; emptyText.text = "3 (default)" }
    private val tsconfig = JBTextField().apply { name = "tsconfig"; emptyText.text = "tsconfig.json (default)" }
    private val apply = JButton("Apply")
    private val reset = JButton("Reset")
    private val message = JBTextArea(4, 25).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        font = UIManager.getFont("Label.font")
        maximumSize = java.awt.Dimension(Int.MAX_VALUE, preferredSize.height)
    }
    private val browseButton = JButton("Browse…")
    private val drafts = mutableMapOf<Path, Draft>()
    private var selected: Path? = null
    private var updating = false
    @Volatile private var disposed = false
    private var fileProblem: String? = null
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val revision = AtomicLong()

    private class Draft(val baseline: XcssConfigFiles.Snapshot) {
        private fun field(key: String): String {
            val value = baseline.json[key] ?: return ""
            return if (key == "tsconfig" && value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotBlank()) {
                value.asString
            } else value.toString()
        }
        val originalSuffix = field("suffixLength")
        val originalTsconfig = field("tsconfig")
        var suffix = originalSuffix
        var tsconfig = originalTsconfig
        val dirty get() = suffix != originalSuffix || tsconfig != originalTsconfig

        fun changes(): Map<String, JsonElement?> {
            val length = suffix.trim().takeIf { it.isNotEmpty() }
            require(length == null || length.matches(Regex("[0-9]+")) && length.toIntOrNull() in 1..16) {
                "Suffix length must be an integer from 1 through 16, or blank to use 3."
            }
            val original = baseline.json["tsconfig"]
            require(tsconfig != originalTsconfig || original == null || original.isJsonPrimitive && original.asJsonPrimitive.isString && original.asString.isNotBlank()) {
                "TypeScript config must be a nonempty path, or clear the field to use tsconfig.json."
            }
            val originalLength = baseline.json["suffixLength"]
            require(suffix != originalSuffix || originalLength == null || originalLength.isJsonPrimitive && originalLength.asJsonPrimitive.isNumber && originalLength.toString().matches(Regex("[0-9]+"))) {
                "Suffix length must be an integer from 1 through 16."
            }
            return buildMap {
                if (suffix != originalSuffix) put("suffixLength", length?.let { JsonPrimitive(it.toInt()) })
                if (tsconfig != originalTsconfig) put("tsconfig", tsconfig.trim().takeIf { it.isNotEmpty() }?.let(::JsonPrimitive))
            }
        }
    }

    init {
        val form = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(12)
        }
        fun row(label: String, control: Component, extra: Component? = null) {
            form.add(JBLabel(label).apply { alignmentX = Component.LEFT_ALIGNMENT })
            form.add(JPanel(BorderLayout(8, 0)).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                add(control, BorderLayout.CENTER)
                extra?.let { add(it, BorderLayout.EAST) }
                maximumSize = java.awt.Dimension(Int.MAX_VALUE, preferredSize.height)
            })
            form.add(Box.createVerticalStrut(JBUI.scale(12)))
        }
        form.add(JBLabel("XCSS config").apply { alignmentX = Component.LEFT_ALIGNMENT; font = font.deriveFont(java.awt.Font.BOLD) })
        form.add(Box.createVerticalStrut(JBUI.scale(12)))
        row("Configuration", selector)
        form.add(location.apply { alignmentX = Component.LEFT_ALIGNMENT })
        form.add(Box.createVerticalStrut(JBUI.scale(12)))
        row("Suffix length (1–16)", suffix)
        row("TypeScript config (relative to the configuration directory)", tsconfig, browseButton)
        form.add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            add(apply); add(Box.createHorizontalStrut(JBUI.scale(8))); add(reset)
            maximumSize = java.awt.Dimension(Int.MAX_VALUE, preferredSize.height)
        })
        form.add(Box.createVerticalStrut(JBUI.scale(8)))
        form.add(message.apply { alignmentX = Component.LEFT_ALIGNMENT })
        component.add(JBScrollPane(form).apply { border = JBUI.Borders.empty() })
        selector.addActionListener { if (!updating) select(selector.selectedItem as? Path) }
        val listener = object : DocumentAdapter() {
            override fun textChanged(event: SwingDocumentEvent) {
                if (updating) return
                selected?.let(drafts::get)?.let { it.suffix = suffix.text; it.tsconfig = tsconfig.text }
                updateActions()
            }
        }
        suffix.document.addDocumentListener(listener)
        tsconfig.document.addDocumentListener(listener)
        apply.addActionListener {
            val draft = selected?.let(drafts::get) ?: return@addActionListener
            attempt {
                val saved = XcssConfigFiles.write(project, draft.baseline, draft.changes())
                drafts[saved.path] = Draft(saved)
                showDraft(saved.path)
                message.text = "Configuration saved."
            }
        }
        reset.addActionListener { selected?.let { drafts.remove(it); showDraft(it) } }
        browseButton.addActionListener {
            selected?.parent?.let { directory -> attempt { browse(directory)?.let { tsconfig.text = relativePath(directory, it) } } }
        }
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any { it.path.endsWith("/xcss.config.json") || it.file?.isDirectory != false }) refresh()
            }
        })
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (FileDocumentManager.getInstance().getFile(event.document)?.name == "xcss.config.json") refresh()
            }
        }, this)
        updateActions()
        refresh()
    }

    private fun displayPath(path: Path): String = projectRoot?.let { root ->
        if (path.startsWith(root)) root.relativize(path).toString().replace('\\', '/') else path.toString()
    } ?: path.toString()

    private fun relativePath(directory: Path, file: Path): String =
        runCatching { directory.relativize(file).toString().replace('\\', '/') }.getOrElse { file.toString() }

    private fun select(path: Path?) {
        selected = path
        if (path != null) showDraft(path) else updateActions()
    }

    private fun showDraft(path: Path) {
        updating = true
        try {
            val draft = drafts.getOrPut(path) { Draft(XcssConfigFiles.read(path)) }
            suffix.text = draft.suffix
            tsconfig.text = draft.tsconfig
            location.text = path.toString()
            suffix.isEnabled = true; tsconfig.isEnabled = true; browseButton.isEnabled = true
            fileProblem = null
            try {
                val current = XcssConfigFiles.read(path)
                require(draft.baseline.text == null || current.text != null) { "Configuration was deleted. Reset before creating it again." }
                val file = LocalFileSystem.getInstance().findFileByNioFile(path)
                require(file?.isWritable != false && (file != null || LocalFileSystem.getInstance().findFileByNioFile(path.parent)?.isWritable == true)) {
                    "Configuration is read-only."
                }
            } catch (error: ProcessCanceledException) { throw error }
            catch (error: Exception) { fileProblem = error.message ?: "Cannot read configuration. Reset to try again." }
            updateActions()
        } catch (error: ProcessCanceledException) {
            throw error
        } catch (error: Exception) {
            suffix.text = ""; tsconfig.text = ""
            location.text = path.toString()
            suffix.isEnabled = false; tsconfig.isEnabled = false; browseButton.isEnabled = false
            apply.isEnabled = false
            apply.text = "Apply"
            reset.isEnabled = true
            message.text = error.message ?: "Cannot read configuration. Fix the file, then Reset."
        } finally { updating = false }
    }

    private fun updateActions() {
        val draft = selected?.let(drafts::get)
        apply.text = if (draft?.baseline?.text == null) "Create config" else "Apply"
        apply.isEnabled = false
        reset.isEnabled = selected != null
        message.text = if (selected == null) "Looking for XCSS configurations…" else " "
        if (draft == null) {
            suffix.isEnabled = false; tsconfig.isEnabled = false; browseButton.isEnabled = false
            return
        }
        attempt {
            draft.changes()
            fileProblem?.let { message.text = it; return@attempt }
            apply.isEnabled = draft.dirty || draft.baseline.text == null
            if (draft.baseline.text == null) message.text = "No configuration file exists here. Create config to save these settings."
        }
    }

    private fun attempt(action: () -> Unit) {
        try { action() }
        catch (error: ProcessCanceledException) { throw error }
        catch (error: Exception) { message.text = error.message ?: "Cannot update configuration." }
    }

    fun refresh() {
        val request = revision.incrementAndGet()
        alarm.cancelAllRequests()
        alarm.addRequest({
            if (disposed || project.isDisposed) return@addRequest
            val paths = ReadAction.computeBlocking<List<Path>, RuntimeException> { discover() }
            ApplicationManager.getApplication().invokeLater {
                if (disposed || project.isDisposed || request != revision.get()) return@invokeLater
                val candidates = paths.toMutableSet()
                drafts.filterValues { it.dirty }.keys.forEach(candidates::add)
                if (candidates.isEmpty()) projectRoot?.let { candidates.add(it.resolve("xcss.config.json")) }
                val sorted = candidates.sortedWith(compareBy<Path> { it != projectRoot?.resolve("xcss.config.json") }.thenBy { it.toString() })
                val next = selected?.takeIf { it in candidates } ?: sorted.firstOrNull()
                drafts.entries.removeIf { !it.value.dirty }
                updating = true
                selector.removeAllItems()
                sorted.forEach(selector::addItem)
                selector.selectedItem = next
                updating = false
                select(next)
                if (next == null) message.text = "No project directory is available for an XCSS configuration."
            }
        }, 150)
    }

    private fun discover(): List<Path> {
        val paths = mutableSetOf<Path>()
        val index = ProjectFileIndex.getInstance(project)
        val ignored = setOf(".git", ".idea", "node_modules", "dist", "target", "build", "coverage", ".gradle", ".gradle-user", ".cache")
        for (root in ProjectRootManager.getInstance(project).contentRoots) {
            if (root.fileSystem.protocol != "file") continue
            VfsUtilCore.iterateChildrenRecursively(root, {
                !it.`is`(VFileProperty.SYMLINK) && !index.isExcluded(it) &&
                    !FileTypeManager.getInstance().isFileIgnored(it) && !(it.isDirectory && it.name in ignored)
            }) {
                if (!it.isDirectory && it.name == "xcss.config.json") paths.add(it.toNioPath().toAbsolutePath().normalize())
                true
            }
        }
        return paths.toList()
    }

    override fun dispose() { disposed = true; revision.incrementAndGet() }
}
