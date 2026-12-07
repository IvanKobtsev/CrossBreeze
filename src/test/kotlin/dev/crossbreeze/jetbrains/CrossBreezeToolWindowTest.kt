package dev.crossbreeze.jetbrains

import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.content.ContentFactory
import java.awt.Component
import java.awt.Container
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.JTextArea

class CrossBreezeToolWindowTest : BasePlatformTestCase() {
    fun testGenerationUsesBaselineInSelectedOutputInsteadOfFilesOrWorkspaceHistory() {
        val root = Files.createTempDirectory("crossbreeze-generation-test")
        val state = project.service<CrossBreezeImportState>()
        val previous = state.state
        state.loadState(CrossBreezeImportState.Data().apply {
            target = root.toString()
            generated.add(target)
            snapshots[target] = """{"format":"crossfigma.snapshot","version":1,"collections":[],"variables":[],"styles":{"text":[],"paint":[],"effect":[],"grid":[]}}"""
        })
        Files.writeString(root.resolve("xcss.config.json"), """{"cross-figma":{"output":"tokens"}}""")
        val tokens = Files.createDirectories(root.resolve("tokens"))
        Files.writeString(tokens.resolve("existing.xcss"), ".button { color: red; }")
        val baseline = Files.createDirectories(root.resolve("with-baseline"))
        Files.writeString(baseline.resolve(".cross-figma.json"), """{"version":1,"names":{}}""")
        val panel = CrossBreezeImportPanel(project, Path.of("."))
        try {
            val output = descendants(panel.component).filterIsInstance<JTextField>().single()
            val generate = descendants(panel.component).filterIsInstance<AbstractButton>().single { it.text == "Generate XCSS" }
            assertEquals("import", crossFigmaGenerationCommand(tokens))
            assertTrue(generate.isEnabled)

            // A baseline selects update even if no generated stylesheets remain.
            output.text = "with-baseline"
            assertEquals("update", crossFigmaGenerationCommand(baseline))
            assertEquals("Update XCSS", generate.text)

            // Switching output must not inherit the previous directory's baseline.
            output.text = "new-output"
            assertEquals("import", crossFigmaGenerationCommand(root.resolve("new-output")))
            assertEquals("Generate XCSS", generate.text)
            output.text = "tokens"
            assertEquals("Generate XCSS", generate.text)
            assertEquals(".button { color: red; }", Files.readString(tokens.resolve("existing.xcss")))
        } finally {
            Disposer.dispose(panel)
            state.loadState(previous)
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    fun testContentCreationWithoutPluginDescriptorCallback() {
        val manager = ContentFactory.getInstance().createContentManager(false, project)
        com.intellij.openapi.util.Disposer.register(testRootDisposable, manager)
        val window = Proxy.newProxyInstance(
            ToolWindow::class.java.classLoader, arrayOf(ToolWindow::class.java)
        ) { _, method, _ ->
            check(method.name == "getContentManager") { "Unexpected call: ${method.name}" }
            manager
        } as ToolWindow

        CrossBreezeToolWindowFactory().createToolWindowContent(project, window)

        assertEquals(1, manager.contentCount)
        assertNotNull(manager.contents.single().component)
    }

    fun testToolbarNavigationAndActionsPreserveSelectedScreen() {
        var settingsOpened = 0
        var reloads = 0
        val panel = CrossBreezeToolWindowPanel(project, { error("Plugin root should only be needed for generation") },
            openSettings = { settingsOpened++ }, reload = { reloads++ })
        Disposer.register(testRootDisposable, panel)
        val buttons = descendants(panel.component).filterIsInstance<AbstractButton>().filter { it.toolTipText?.startsWith("Open ") == true || it.toolTipText == "Reload CrossBreeze" }
        assertEquals(listOf("Open XCSS config", "Open XCSS check report", "Open CrossFigma",
            "Open CrossBreeze settings", "Reload CrossBreeze"), buttons.map { it.toolTipText })
        buttons.forEach { assertEquals(it.toolTipText, it.accessibleContext.accessibleName) }
        assertNotNull(buttons[0].icon)
        assertNotNull(buttons[1].icon)
        assertNotNull(buttons[2].icon)
        assertNull(buttons[2].text)
        val tabs = buttons.filterIsInstance<JToggleButton>()
        fun assertScreen(index: Int, message: String) {
            assertEquals(listOf(tabs[index]), tabs.filter { it.isSelected })
            assertTrue(visibleDescendants(panel.component).filterIsInstance<JLabel>().any { it.text == message })
        }
        assertScreen(0, "XCSS config")
        tabs[0].doClick()
        assertScreen(0, "XCSS config")
        tabs[1].doClick()
        assertScreen(1, "XCSS check report is not implemented yet.")
        buttons[3].doClick()
        buttons[4].doClick()
        assertEquals(1, settingsOpened)
        assertEquals(1, reloads)
        assertScreen(1, "XCSS check report is not implemented yet.")
        assertFalse(descendants(panel.component).filterIsInstance<AbstractButton>().any { it.text == "Receive design tokens from CrossFigma" })
        tabs[2].doClick()
        assertEquals(listOf(tabs[2]), tabs.filter { it.isSelected })
        assertTrue(visibleDescendants(panel.component).filterIsInstance<AbstractButton>().any { it.text == "Receive design tokens from CrossFigma" })
        val removed = setOf("Inspect language service", "Choose project/package directory", "Reload configuration", "Open XCSS config in editor")
        assertFalse(descendants(panel.component).filterIsInstance<AbstractButton>().any { it.text in removed })
        tabs[0].doClick()
        assertFalse(visibleDescendants(panel.component).filterIsInstance<AbstractButton>().any { it.text == "Receive design tokens from CrossFigma" })
    }

    fun testCrossFigmaEditsSurviveNavigationAndReload() {
        val root = Files.createTempDirectory("crossbreeze-tabs-test")
        val state = project.service<CrossBreezeImportState>()
        val previous = state.state
        state.loadState(CrossBreezeImportState.Data().apply {
            target = root.toString()
            snapshots[target] = """{"format":"crossfigma.snapshot","version":1,"collections":[],"variables":[],"styles":{"text":[],"paint":[],"effect":[],"grid":[]}}"""
        })
        Files.writeString(root.resolve("xcss.config.json"), """{"cross-figma":{"output":"tokens","units":{"exact":{"a":"px"}}}}""")
        var reloads = 0
        val panel = CrossBreezeToolWindowPanel(project, { Path.of(".") }, reload = { reloads++ })
        try {
            fun click(tooltip: String) = descendants(panel.component).filterIsInstance<AbstractButton>()
                .single { it.toolTipText == tooltip }.doClick()
            click("Open CrossFigma")
            val output = visibleDescendants(panel.component).filterIsInstance<JTextField>().single()
            output.text = "unsaved-output"
            val table = descendants(panel.component).filterIsInstance<JTable>().last()
            val model = table.model
            assertTrue(table.editCellAt(0, 2))
            (table.editorComponent as JTextField).text = "rem"
            click("Open XCSS config")
            click("Open XCSS check report")
            click("Reload CrossBreeze")
            click("Open CrossFigma")
            assertEquals(1, reloads)
            assertSame(table, descendants(panel.component).filterIsInstance<JTable>().last())
            assertSame(model, table.model)
            assertEquals("unsaved-output", output.text)
            assertTrue(table.isEditing)
            assertEquals("rem", (table.editorComponent as JTextField).text)
            table.cellEditor.stopCellEditing()
            assertEquals("rem", table.getValueAt(0, 2))
            assertTrue(Files.readString(root.resolve("xcss.config.json")).contains("\"a\":\"px\""))
        } finally {
            Disposer.dispose(panel)
            state.loadState(previous)
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    fun testWaitingSurvivesTabChanges() {
        val root = Files.createTempDirectory("crossbreeze-waiting-tabs-test")
        val state = project.service<CrossBreezeImportState>()
        val previous = state.state
        state.loadState(CrossBreezeImportState.Data().apply { target = root.toString() })
        val panel = CrossBreezeToolWindowPanel(project, { Path.of(".") })
        try {
            fun open(tooltip: String) = descendants(panel.component).filterIsInstance<AbstractButton>()
                .single { it.toolTipText == tooltip }.doClick()
            open("Open CrossFigma")
            visibleDescendants(panel.component).filterIsInstance<AbstractButton>().single { it.text == "Receive design tokens from CrossFigma" }.doClick()
            open("Open XCSS config")
            open("Open XCSS check report")
            open("Open CrossFigma")
            assertTrue(visibleDescendants(panel.component).filterIsInstance<JTextArea>().any { it.text.contains("Waiting to receive tokens") })
            visibleDescendants(panel.component).filterIsInstance<AbstractButton>().single { it.text == "Cancel waiting" }.doClick()
            assertTrue(visibleDescendants(panel.component).filterIsInstance<AbstractButton>().any { it.text == "Receive design tokens from CrossFigma" })
        } finally {
            Disposer.dispose(panel)
            state.loadState(previous)
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    private fun descendants(component: Component): List<Component> = listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()

    private fun visibleDescendants(component: Component): List<Component> = if (!component.isVisible) emptyList() else
        listOf(component) + if (component is Container) component.components.flatMap(::visibleDescendants) else emptyList()
}
