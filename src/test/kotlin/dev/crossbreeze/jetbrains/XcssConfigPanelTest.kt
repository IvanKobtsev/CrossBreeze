package dev.crossbreeze.jetbrains

import com.google.gson.JsonPrimitive
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import java.awt.Component
import java.awt.Container
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JTextField
import javax.swing.JTextArea

class XcssConfigPanelTest : BasePlatformTestCase() {
    private val descriptor = LightProjectDescriptor()
    override fun getProjectDescriptor() = descriptor
    override fun createTempDirTestFixture() = TempDirTestFixtureImpl()
    private lateinit var root: Path

    override fun setUp() {
        super.setUp()
        val marker = myFixture.tempDirFixture.createFile("marker.txt", "")
        PsiTestUtil.addContentRoot(module, marker.parent)
        root = marker.parent.toNioPath()
    }

    private fun file(relative: String, text: String) = myFixture.tempDirFixture.createFile(relative, text)
    private fun panel(browse: (Path) -> Path? = { null }) = XcssConfigPanel(project, root, browse).also {
        Disposer.register(testRootDisposable, it)
        waitFor(it) { controls<JComboBox<*>>(it).single().itemCount > 0 }
    }
    private fun descendants(component: Component): List<Component> = listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()
    private inline fun <reified T> controls(panel: XcssConfigPanel) = descendants(panel.component).filterIsInstance<T>()
    private fun field(panel: XcssConfigPanel, name: String) = controls<JTextField>(panel).single { it.name == name }
    private fun button(panel: XcssConfigPanel, text: String) = controls<JButton>(panel).single { it.text == text }
    private fun waitFor(panel: XcssConfigPanel, condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching("Config panel did not update: ${controls<JLabel>(panel).map { it.text }}", condition, 10)

    fun testDiscoverySkipsIgnoredAndExcludedDirectoriesAndSortsRootFirst() {
        file("packages/z/xcss.config.json", "{}")
        file("packages/a/xcss.config.json", "{}")
        file("xcss.config.json", "{}")
        file("node_modules/pkg/xcss.config.json", "{}")
        file("build/xcss.config.json", "{}")
        val excluded = file("excluded/xcss.config.json", "{}").parent
        PsiTestUtil.addExcludedRoot(module, excluded)
        val panel = panel()
        val selector = controls<JComboBox<*>>(panel).single()
        assertEquals(listOf("xcss.config.json", "packages/a/xcss.config.json", "packages/z/xcss.config.json"),
            (0 until selector.itemCount).map { root.relativize(selector.getItemAt(it) as Path).toString().replace('\\', '/') })
        assertEquals(root.resolve("xcss.config.json"), selector.selectedItem)
    }

    fun testMissingConfigRequiresExplicitCreationAndOmittedDefaultsStayOmitted() {
        val panel = panel()
        val path = root.resolve("xcss.config.json")
        assertFalse(Files.exists(path))
        assertEquals("", field(panel, "suffixLength").text)
        assertEquals("", field(panel, "tsconfig").text)
        assertTrue(button(panel, "Create config").isEnabled)
        button(panel, "Create config").doClick()
        assertEquals(0, XcssConfigFiles.read(path).json.size())
        assertFalse(button(panel, "Apply").isEnabled)
        field(panel, "tsconfig").text = "./tsconfig.app.json"
        button(panel, "Apply").doClick()
        val saved = XcssConfigFiles.read(path).json
        assertFalse(saved.has("suffixLength"))
        assertEquals("./tsconfig.app.json", saved["tsconfig"].asString)
    }

    fun testValidationBrowseResetAndOptionalSettings() {
        file("xcss.config.json", """{"suffixLength":3,"tsconfig":"tsconfig.app.json","other":{"keep":true}}""")
        val selectedFile = file("app/tsconfig.json", "{}")
        val panel = panel { directory -> assertEquals(root, directory); selectedFile.toNioPath() }
        for (value in listOf("0", "17", "1.5", "abc", "99999999999999999999")) {
            field(panel, "suffixLength").text = value
            assertFalse(button(panel, "Apply").isEnabled)
        }
        field(panel, "suffixLength").text = "16"
        button(panel, "Browse…").doClick()
        assertEquals("app/tsconfig.json", field(panel, "tsconfig").text)
        button(panel, "Apply").doClick()
        assertEquals(16, XcssConfigFiles.read(root.resolve("xcss.config.json")).json["suffixLength"].asInt)
        field(panel, "suffixLength").text = "1"
        button(panel, "Reset").doClick()
        assertEquals("16", field(panel, "suffixLength").text)
        field(panel, "suffixLength").text = ""
        field(panel, "tsconfig").text = ""
        button(panel, "Apply").doClick()
        val saved = XcssConfigFiles.read(root.resolve("xcss.config.json")).json
        assertFalse(saved.has("suffixLength"))
        assertFalse(saved.has("tsconfig"))
        assertTrue(saved.getAsJsonObject("other")["keep"].asBoolean)
    }

    fun testDraftsSurviveSelectionRefreshAndConflicts() {
        file("a/xcss.config.json", "{}")
        val b = file("b/xcss.config.json", "{}")
        val panel = panel()
        val selector = controls<JComboBox<*>>(panel).single()
        field(panel, "suffixLength").text = "6"
        selector.selectedIndex = 1
        field(panel, "tsconfig").text = "app.json"
        selector.selectedIndex = 0
        assertEquals("6", field(panel, "suffixLength").text)
        file("a/xcss.config.json", """{"suffixLength":9}""")
        panel.refresh()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals("6", field(panel, "suffixLength").text)
        button(panel, "Apply").doClick()
        assertEquals(9, XcssConfigFiles.read(root.resolve("a/xcss.config.json")).json["suffixLength"].asInt)
        assertEquals("6", field(panel, "suffixLength").text)
        assertTrue(controls<JTextArea>(panel).any { it.text.contains("changed elsewhere") })
        button(panel, "Reset").doClick()
        assertEquals("9", field(panel, "suffixLength").text)
        selector.selectedIndex = 1
        assertEquals("app.json", field(panel, "tsconfig").text)
        button(panel, "Apply").doClick()
        assertEquals("app.json", XcssConfigFiles.read(b.toNioPath()).json["tsconfig"].asString)
    }

    fun testCleanFormsRefreshAndNewConfigsAreDiscovered() {
        file("a/xcss.config.json", "{}")
        val panel = panel()
        file("a/xcss.config.json", """{"suffixLength":7}""")
        file("b/xcss.config.json", "{}")
        waitFor(panel) { controls<JComboBox<*>>(panel).single().itemCount == 2 && field(panel, "suffixLength").text == "7" }
    }

    fun testMalformedJsonAndNonObjectFilesCannotBeOverwritten() {
        val config = file("xcss.config.json", "[]")
        val panel = panel()
        assertFalse(field(panel, "suffixLength").isEnabled)
        assertFalse(button(panel, "Apply").isEnabled)
        file("xcss.config.json", "{ broken")
        button(panel, "Reset").doClick()
        assertFalse(field(panel, "suffixLength").isEnabled)
        assertEquals("{ broken", Files.readString(config.toNioPath()))
        file("xcss.config.json", "{}")
        button(panel, "Reset").doClick()
        assertTrue(field(panel, "suffixLength").isEnabled)
    }

    fun testStrictJsonAndNonObjectValidation() {
        for (text in listOf("[]", "null", "{unquoted:1}", "{\"a\":1,}", "{/*comment*/}", "{} {}")) {
            try { XcssConfigFiles.parse(text); fail("Accepted invalid config: $text") } catch (_: IllegalArgumentException) { }
            catch (_: com.google.gson.JsonParseException) { }
        }
    }

    fun testIndependentSectionsMergeInEitherSaveOrder() {
        val config = file("xcss.config.json", """{"unknown":{"keep":true},"cross-figma":{"output":"tokens"}}""")
        val baseline = XcssConfigFiles.read(config.toNioPath())
        val figma = XcssConfigFiles.parse("""{"output":"generated"}""")
        XcssConfigFiles.write(project, baseline, mapOf("suffixLength" to JsonPrimitive(5)))
        XcssConfigFiles.write(project, baseline, mapOf("cross-figma" to figma))
        var saved = XcssConfigFiles.read(config.toNioPath())
        assertEquals(5, saved.json["suffixLength"].asInt)
        assertEquals("generated", saved.json.getAsJsonObject("cross-figma")["output"].asString)
        assertTrue(saved.json.getAsJsonObject("unknown")["keep"].asBoolean)
        val nextBaseline = saved
        XcssConfigFiles.write(project, nextBaseline, mapOf("cross-figma" to XcssConfigFiles.parse("""{"output":"updated"}""")))
        XcssConfigFiles.write(project, nextBaseline, mapOf("tsconfig" to JsonPrimitive("app.json")))
        saved = XcssConfigFiles.read(config.toNioPath())
        assertEquals("updated", saved.json.getAsJsonObject("cross-figma")["output"].asString)
        assertEquals("app.json", saved.json["tsconfig"].asString)
    }

    fun testUnsavedEditorChangesBlockWrites() {
        val config = file("xcss.config.json", "{}")
        val baseline = XcssConfigFiles.read(config.toNioPath())
        val document = requireNotNull(FileDocumentManager.getInstance().getDocument(config))
        WriteCommandAction.runWriteCommandAction(project) { document.setText("{\"suffixLength\":8}") }
        try {
            XcssConfigFiles.write(project, baseline, mapOf("suffixLength" to JsonPrimitive(5)))
            fail("Overwrote unsaved editor changes")
        } catch (expected: IllegalArgumentException) { assertTrue(expected.message!!.contains("Save configuration changes")) }
        assertEquals("{}", Files.readString(config.toNioPath()))
        assertEquals("{\"suffixLength\":8}", document.text)
        FileDocumentManager.getInstance().saveDocument(document)
    }

    fun testReadOnlyAndDeletedFilesBlockWrites() {
        val config = file("xcss.config.json", "{}")
        val baseline = XcssConfigFiles.read(config.toNioPath())
        WriteAction.run<RuntimeException> { config.isWritable = false }
        try {
            try {
                XcssConfigFiles.write(project, baseline, mapOf("suffixLength" to JsonPrimitive(5)))
                fail("Wrote read-only configuration")
            } catch (expected: IllegalArgumentException) { assertEquals("Configuration is read-only.", expected.message) }
        } finally { WriteAction.run<RuntimeException> { config.isWritable = true } }
        WriteAction.run<RuntimeException> { config.delete(this) }
        try {
            XcssConfigFiles.write(project, baseline, mapOf("suffixLength" to JsonPrimitive(5)))
            fail("Recreated deleted config without Reset")
        } catch (expected: IllegalArgumentException) { assertTrue(expected.message!!.contains("deleted")) }
        assertFalse(Files.exists(baseline.path))
    }

    fun testApplyIsUndoableAndDoesNotSaveOtherDocuments() {
        val config = file("xcss.config.json", "{}")
        val other = file("other.json", "{}")
        val documents = FileDocumentManager.getInstance()
        val otherDocument = requireNotNull(documents.getDocument(other))
        WriteCommandAction.runWriteCommandAction(project) { otherDocument.setText("{\"draft\":true}") }
        XcssConfigFiles.write(project, XcssConfigFiles.read(config.toNioPath()), mapOf("suffixLength" to JsonPrimitive(5)))
        assertEquals("{}", Files.readString(other.toNioPath()))
        assertTrue(documents.isDocumentUnsaved(otherDocument))
        val undo = UndoManager.getInstance(project)
        assertTrue(undo.isUndoAvailable(null))
        undo.undo(null)
        assertEquals("{}", requireNotNull(documents.getDocument(config)).text)
        documents.saveDocument(requireNotNull(documents.getDocument(config)))
        documents.saveDocument(otherDocument)
    }

    fun testConfigCreationIsUndoable() {
        val path = root.resolve("xcss.config.json")
        XcssConfigFiles.write(project, XcssConfigFiles.read(path), emptyMap())
        assertTrue(Files.exists(path))
        val undo = UndoManager.getInstance(project)
        assertTrue(undo.isUndoAvailable(null))
        undo.undo(null)
        assertFalse(Files.exists(path))
    }

    fun testInvalidFieldTypesCanBeCorrectedInTheForm() {
        file("xcss.config.json", """{"suffixLength":"3","tsconfig":""}""")
        val panel = panel()
        assertFalse(button(panel, "Apply").isEnabled)
        field(panel, "suffixLength").text = "3"
        field(panel, "tsconfig").text = ""
        assertTrue(button(panel, "Apply").isEnabled)
        button(panel, "Apply").doClick()
        val saved = XcssConfigFiles.read(root.resolve("xcss.config.json")).json
        assertTrue(saved["suffixLength"].asJsonPrimitive.isNumber)
        assertFalse(saved.has("tsconfig"))
    }
}
