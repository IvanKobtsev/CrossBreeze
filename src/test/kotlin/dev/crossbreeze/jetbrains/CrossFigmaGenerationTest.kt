package dev.crossbreeze.jetbrains

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Component
import java.awt.Container
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import javax.swing.JButton
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.table.DefaultTableModel

class CrossFigmaGenerationTest : BasePlatformTestCase() {
    private lateinit var root: Path
    private lateinit var panel: CrossBreezeImportPanel
    private lateinit var previous: CrossBreezeImportState.Data
    private val errors = mutableListOf<Notification>()

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("crossbreeze-generation-test")
        val state = project.service<CrossBreezeImportState>()
        previous = state.state
        state.loadState(CrossBreezeImportState.Data().apply {
            target = root.toString()
            snapshots[target] = """{"format":"crossfigma.snapshot","version":1,"collections":[{"id":"c","name":"Tokens","defaultModeId":"base","modes":[{"modeId":"base","name":"Base"}]}],"variables":[{"id":"v","name":"a","variableCollectionId":"c","resolvedType":"FLOAT","valuesByMode":{"base":16}}],"styles":{"text":[],"paint":[],"effect":[],"grid":[]}}"""
        })
        Files.writeString(root.resolve("xcss.config.json"), """{"cross-figma":{"output":"generated","units":{"exact":{"a":"px","b":"rem"}}}}""")
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                if (notification.groupId == "CrossBreeze" && notification.type == NotificationType.ERROR) errors.add(notification)
            }
        })
        val os = if (System.getProperty("os.name").startsWith("Windows")) "windows" else if (System.getProperty("os.name").startsWith("Mac")) "mac" else "linux"
        val arch = if (System.getProperty("os.arch") in listOf("aarch64", "arm64")) "arm64" else "x86_64"
        panel = CrossBreezeImportPanel(project, Path.of("dist/native/$os-$arch").toAbsolutePath())
    }

    override fun tearDown() {
        try {
            panel.dispose()
            errors.forEach { it.expire() }
            project.service<CrossBreezeImportState>().loadState(previous)
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        } finally { super.tearDown() }
    }

    private fun descendants(component: Component): List<Component> = if (!component.isVisible) emptyList() else listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()
    private fun click(text: String) = descendants(panel.component).filterIsInstance<JButton>().single { it.text == text }.doClick()

    fun testRemovingEditedRowCancelsEditorBeforeDeletingModelRow() {
        val table = descendants(panel.component).filterIsInstance<JTable>().last()
        table.setRowSelectionInterval(1, 1)
        assertTrue(table.editCellAt(1, 1))
        val editor = table.cellEditor
        val remove = descendants(panel.component).filterIsInstance<JButton>().last { it.text == "Remove row" }
        remove.doClick()
        assertFalse(table.isEditing)
        editor.stopCellEditing() // A late editor event must not write into the deleted row.
        assertEquals(1, table.rowCount)
        click("Generate XCSS")
        PlatformTestUtil.waitWithEventsDispatching("XCSS import", { descendants(panel.component).filterIsInstance<JButton>().any { it.text == "Update XCSS" && it.isEnabled } || errors.isNotEmpty() }, 30000)
        assertEmpty(errors)
    }

    fun testGenerationCommitsEditorAndDetachesOldTablesOnEveryReload() {
        assertFalse(com.intellij.openapi.application.ApplicationManager.getApplication().isWriteAccessAllowed)
        val table = descendants(panel.component).filterIsInstance<JTable>().last()
        val model = table.model as DefaultTableModel
        val listenerCount = model.tableModelListeners.size
        assertTrue(table.editCellAt(1, 2))
        (table.editorComponent as JTextField).text = "px"
        click("Generate XCSS")
        PlatformTestUtil.waitWithEventsDispatching("XCSS import", { descendants(panel.component).filterIsInstance<JButton>().any { it.text == "Update XCSS" && it.isEnabled } || errors.isNotEmpty() }, 30000)
        assertEmpty(errors)
        assertTrue(Files.exists(root.resolve("generated/.cross-figma.json")))
        assertTrue(Files.readString(root.resolve("generated/globals.gen.xcss")).contains("16px"))
        assertFalse(table.isEditing)
        assertNotSame(model, table.model)
        val nextTable = descendants(panel.component).filterIsInstance<JTable>().last()
        assertEquals(listenerCount, (nextTable.model as DefaultTableModel).tableModelListeners.size)
        assertEquals("px", nextTable.getValueAt(1, 2))
        click("Update XCSS")
        PlatformTestUtil.waitWithEventsDispatching("XCSS update", { descendants(panel.component).filterIsInstance<JButton>().any { it.text == "Update XCSS" && it.isEnabled } || errors.isNotEmpty() }, 30000)
        assertEmpty(errors)
    }

    fun testCliFailureNotifiesAndAllowsRetry() {
        Files.writeString(root.resolve("generated"), "A file blocks the output directory")
        click("Generate XCSS")
        PlatformTestUtil.waitWithEventsDispatching("CLI failure notification", { errors.isNotEmpty() }, 30000)
        assertEquals(1, errors.size)
        assertTrue(errors.single().content.contains("IllegalStateException"))
        assertTrue(errors.single().content.contains("os error"))
        assertTrue(descendants(panel.component).filterIsInstance<JTextArea>().all { it.text.isBlank() })
        Files.delete(root.resolve("generated"))
        errors.single().expire()
        errors.clear()
        click("Generate XCSS")
        PlatformTestUtil.waitWithEventsDispatching("Retry import", { descendants(panel.component).filterIsInstance<JButton>().any { it.text == "Update XCSS" && it.isEnabled } || errors.isNotEmpty() }, 30000)
        assertEmpty(errors)
        assertTrue(Files.exists(root.resolve("generated/globals.gen.xcss")))
    }

    fun testFailureAppearsInNotificationWithFullDetailsInsteadOfToolWindow() {
        // Trigger an error through the same button handler as a generation failure.
        Files.writeString(root.resolve("xcss.config.json"), "{}")
        click("Generate XCSS")
        assertEquals(1, errors.size)
        val notification = errors.single()
        assertTrue(notification.content.contains("changed elsewhere"))
        assertTrue(notification.content.contains("IllegalArgumentException"))
        assertTrue(notification.content.contains("CrossBreezeImportPanel.save"))
        assertEquals("Show full error", notification.actions.single().templatePresentation.text)
        assertTrue(descendants(panel.component).filterIsInstance<JTextArea>().all { !it.text.contains("changed elsewhere") })
    }
}
