package dev.crossbreeze.jetbrains

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Component
import java.awt.Container
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.CompletableFuture
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.JTextField

class CrossFigmaFlowTest : BasePlatformTestCase() {
    private lateinit var root: Path
    private lateinit var previous: CrossBreezeImportState.Data
    private val panels = mutableListOf<CrossBreezeImportPanel>()
    private val errors = mutableListOf<Notification>()
    private val snapshot = """{"format":"crossfigma.snapshot","version":1,"collections":[],"variables":[],"styles":{"text":[],"paint":[],"effect":[],"grid":[]}}"""

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("crossbreeze-flow-test")
        val state = project.service<CrossBreezeImportState>()
        previous = state.state
        state.loadState(CrossBreezeImportState.Data().apply { target = root.toString() })
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                if (notification.groupId == "CrossBreeze" && notification.type == NotificationType.ERROR) errors.add(notification)
            }
        })
    }

    override fun tearDown() {
        try {
            panels.forEach { it.dispose() }
            errors.forEach { it.expire() }
            project.service<CrossBreezeImportState>().loadState(previous)
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        } finally { super.tearDown() }
    }

    private fun panel(pluginRoot: Path = Path.of(".")) = CrossBreezeImportPanel(project, pluginRoot).also(panels::add)
    private fun visible(component: Component): List<Component> = if (!component.isVisible) emptyList() else listOf(component) +
        if (component is Container) component.components.flatMap(::visible) else emptyList()
    private fun buttons(panel: CrossBreezeImportPanel) = visible(panel.component).filterIsInstance<JButton>()
    private fun click(panel: CrossBreezeImportPanel, text: String) = buttons(panel).single { it.text == text }.doClick()
    private fun receive(panel: CrossBreezeImportPanel) = click(panel, "Receive design tokens from CrossFigma")
    private fun messages(panel: CrossBreezeImportPanel) = visible(panel.component).mapNotNull {
        when (it) { is JTextArea -> it.text; is JLabel -> it.text; else -> null }
    }.joinToString("\n")
    private fun configured(cache: Boolean = true) {
        Files.writeString(root.resolve("xcss.config.json"), """{"cross-figma":{"output":"generated"}}""")
        if (cache) project.service<CrossBreezeImportState>().state.snapshots[root.toString()] = snapshot
    }

    private fun post(body: String): Int {
        val request = CompletableFuture.supplyAsync {
            val connection = URI("http://127.0.0.1:38473/design-tokens").toURL().openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 3000; connection.readTimeout = 3000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
                val code = connection.responseCode
                (if (code < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes() }
                code
            } finally { connection.disconnect() }
        }
        PlatformTestUtil.waitWithEventsDispatching("Snapshot delivery", { request.isDone }, 10)
        return request.get()
    }

    fun testMissingAndBlankOutputShowOnlySetupEvenWithCachedSnapshot() {
        project.service<CrossBreezeImportState>().state.snapshots[root.toString()] = snapshot
        for (config in listOf<String?>(null, "{}", """{"cross-figma":{}}""", """{"cross-figma":{"output":"  "}}""")) {
            if (config == null) Files.deleteIfExists(root.resolve("xcss.config.json")) else Files.writeString(root.resolve("xcss.config.json"), config)
            val panel = panel()
            assertEquals(listOf("Receive design tokens from CrossFigma", "Import design tokens from JSON snapshot"), buttons(panel).map { it.text })
            assertTrue(buttons(panel)[0].isDefaultButton)
            assertFalse(buttons(panel)[1].isEnabled)
            assertEmpty(buttons(panel)[1].actionListeners.toList())
            buttons(panel)[1].doClick()
            assertTrue(messages(panel).contains("Set up CrossFigma"))
            assertFalse(visible(panel.component).any { it is JTable || it is JTextField })
            assertFalse(messages(panel).contains("Target:"))
            panel.dispose()
        }
        assertEmpty(errors)
    }

    fun testConfiguredProjectUsesCachedSnapshotOrReceivePrompt() {
        configured(cache = false)
        val noSnapshot = panel()
        assertEquals(2, buttons(noSnapshot).size)
        assertTrue(messages(noSnapshot).contains("update your existing XCSS setup"))
        project.service<CrossBreezeImportState>().state.snapshots[root.toString()] = snapshot
        val cached = panel()
        assertEquals(3, visible(cached.component).filterIsInstance<JTable>().size)
        assertTrue(buttons(cached).any { it.text == "Generate XCSS" })
        assertFalse(buttons(cached).any { it.text == "Cancel waiting" || it.text == "Save config" })
    }

    fun testWaitingCanBeCancelledAndReceiverReleased() {
        val panel = panel()
        receive(panel)
        assertTrue(messages(panel).contains("Waiting to receive tokens"))
        assertTrue(messages(panel).contains("Send design tokens to CrossBreeze"))
        assertEquals(listOf("Cancel waiting"), buttons(panel).map { it.text })
        click(panel, "Cancel waiting")
        assertEquals(2, buttons(panel).size)
        assertFalse(Files.exists(root.resolve("xcss.config.json")))
        val owner = Any()
        try { SnapshotReceiver.start(owner) {} } finally { SnapshotReceiver.stop(owner) }
    }

    fun testInvalidDeliveryKeepsWaitingAndValidDeliveryDoesNotWriteConfig() {
        val panel = panel()
        receive(panel)
        assertEquals(400, post("{}"))
        assertTrue(messages(panel).contains("Waiting to receive tokens"))
        assertEquals(200, post(snapshot))
        assertEquals(3, visible(panel.component).filterIsInstance<JTable>().size)
        assertTrue(buttons(panel).any { it.text == "Generate XCSS" })
        assertFalse(Files.exists(root.resolve("xcss.config.json")))
        assertFalse(Files.exists(root.resolve("src/styles/generated")))
        assertFalse(buttons(panel).single { it.name == "disabledSnapshotImport" }.isEnabled)
        assertEquals(snapshot, project.service<CrossBreezeImportState>().state.snapshots[root.toString()])
        assertEmpty(errors)
    }

    fun testStartupFailureLeavesSetupScreenIntact() {
        val owner = Any()
        SnapshotReceiver.start(owner) {}
        try {
            val panel = panel()
            receive(panel)
            assertEquals(2, buttons(panel).size)
            assertTrue(messages(panel).contains("Set up CrossFigma"))
            assertEquals(1, errors.size)
            assertTrue(errors.single().content.contains("Another project is already waiting"))
        } finally { SnapshotReceiver.stop(owner) }
    }

    fun testFirstReceiveThenGenerateCreatesConfigurationAndOutput() {
        val os = if (System.getProperty("os.name").startsWith("Windows")) "windows" else if (System.getProperty("os.name").startsWith("Mac")) "mac" else "linux"
        val arch = if (System.getProperty("os.arch") in listOf("aarch64", "arm64")) "arm64" else "x86_64"
        val panel = panel(Path.of("dist/native/$os-$arch").toAbsolutePath())
        receive(panel)
        assertEquals(200, post(snapshot))
        assertFalse(Files.exists(root.resolve("xcss.config.json")))
        click(panel, "Generate XCSS")
        PlatformTestUtil.waitWithEventsDispatching("First XCSS generation", {
            buttons(panel).any { it.text == "Update XCSS" && it.isEnabled } || errors.isNotEmpty()
        }, 30)
        assertEmpty(errors)
        assertEquals("src/styles/generated", XcssConfigFiles.read(root.resolve("xcss.config.json")).json.getAsJsonObject("cross-figma")["output"].asString)
        assertTrue(Files.exists(root.resolve("src/styles/generated/.cross-figma.json")))
        assertFalse(buttons(panel).single { it.name == "disabledSnapshotImport" }.isEnabled)
    }

    fun testCancelPreservesFormAndUnsavedChangesRequireConfirmation() {
        configured()
        val panel = panel()
        val output = visible(panel.component).filterIsInstance<JTextField>().single()
        output.text = "unsaved-output"
        val table = visible(panel.component).filterIsInstance<JTable>().last()
        var prompts = 0
        val previousDialog = TestDialogManager.setTestDialog(TestDialog { prompts++; Messages.NO })
        try {
            receive(panel)
            assertSame(output, visible(panel.component).filterIsInstance<JTextField>().single())
            assertEquals(1, prompts)
            TestDialogManager.setTestDialog(TestDialog { prompts++; Messages.YES })
            receive(panel)
            assertTrue(messages(panel).contains("Waiting to receive tokens"))
            click(panel, "Cancel waiting")
            assertEquals("unsaved-output", output.text)
            assertSame(table, visible(panel.component).filterIsInstance<JTable>().last())
            assertEquals(2, prompts)
        } finally { TestDialogManager.setTestDialog(previousDialog) }
        assertEquals("generated", XcssConfigFiles.read(root.resolve("xcss.config.json")).json.getAsJsonObject("cross-figma")["output"].asString)
    }

    fun testDisposalReleasesWaitingReceiver() {
        val panel = panel()
        receive(panel)
        panel.dispose()
        val owner = Any()
        try { SnapshotReceiver.start(owner) {} } finally { SnapshotReceiver.stop(owner) }
    }
}
