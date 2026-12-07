package dev.crossbreeze.jetbrains

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.google.gson.JsonParser
import java.awt.Component
import java.awt.Container
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import javax.swing.JButton
import javax.swing.JTextField

class CrossFigmaConfigurationTest : BasePlatformTestCase() {
    fun testGenerateSavesConfigurationAndPreservesUnrelatedConfiguration() {
        val root = Files.createTempDirectory("crossbreeze-config-test")
        val state = project.service<CrossBreezeImportState>()
        val old = state.state
        val data = CrossBreezeImportState.Data()
        data.target = root.toString()
        data.snapshots[root.toString()] = """{"format":"crossfigma.snapshot","version":1,"collections":[],"variables":[],"styles":{"text":[],"paint":[],"effect":[],"grid":[]}}"""
        state.loadState(data)
        val config = root.resolve("xcss.config.json")
        Files.writeString(config, """{"other":{"keep":true},"cross-figma":{"output":"tokens"}}""")
        val os = if (System.getProperty("os.name").startsWith("Windows")) "windows" else if (System.getProperty("os.name").startsWith("Mac")) "mac" else "linux"
        val arch = if (System.getProperty("os.arch") in listOf("aarch64", "arm64")) "arm64" else "x86_64"
        val panel = CrossBreezeImportPanel(project, Path.of("dist/native/$os-$arch").toAbsolutePath())
        fun descendants(component: Component): List<Component> = if (!component.isVisible) emptyList() else listOf(component) + if (component is Container) component.components.flatMap(::descendants) else emptyList()
        fun generate() {
            descendants(panel.component).filterIsInstance<JButton>().single { it.text in listOf("Generate XCSS", "Update XCSS") }.doClick()
            PlatformTestUtil.waitWithEventsDispatching("XCSS generation", {
                descendants(panel.component).filterIsInstance<JButton>().any { it.text == "Update XCSS" && it.isEnabled }
            }, 30)
        }
        try {
            assertFalse(Files.exists(root.resolve("tokens")))
            val controls = descendants(panel.component)
            controls.filterIsInstance<JTextField>().single().text = "new-tokens"
            assertFalse(controls.filterIsInstance<JButton>().any { it.text in listOf("Save config", "Create XCSS config") })
            assertEquals("tokens", XcssConfigFiles.read(config).json.getAsJsonObject("cross-figma")["output"].asString)
            generate()
            val saved = JsonParser.parseString(Files.readString(config)).asJsonObject
            assertTrue(saved.getAsJsonObject("other")["keep"].asBoolean)
            assertEquals("new-tokens", saved.getAsJsonObject("cross-figma")["output"].asString)
            assertTrue(Files.exists(root.resolve("new-tokens")))
            assertFalse(descendants(panel.component).filterIsInstance<JButton>().single { it.name == "disabledSnapshotImport" }.isEnabled)
            // The retained CrossFigma form must merge general settings saved from the first tab.
            val generalBaseline = XcssConfigFiles.read(config)
            XcssConfigFiles.write(project, generalBaseline, mapOf("suffixLength" to com.google.gson.JsonPrimitive(8)))
            generate()
            val merged = XcssConfigFiles.read(config).json
            assertEquals(8, merged["suffixLength"].asInt)
            assertEquals("new-tokens", merged.getAsJsonObject("cross-figma")["output"].asString)
            XcssConfigFiles.write(project, generalBaseline, mapOf("tsconfig" to com.google.gson.JsonPrimitive("app.json")))
            assertEquals("new-tokens", XcssConfigFiles.read(config).json.getAsJsonObject("cross-figma")["output"].asString)
            Files.writeString(config, """{"external":true}""")
            controls.filterIsInstance<JTextField>().single().text = "overwrite"
            descendants(panel.component).filterIsInstance<JButton>().single { it.text == "Generate XCSS" }.doClick()
            assertEquals("""{"external":true}""", Files.readString(config))
        } finally {
            panel.dispose(); state.loadState(old)
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
