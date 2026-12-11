package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.lookup.Lookup
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.testFramework.replaceService
import java.util.concurrent.atomic.AtomicBoolean

/** Exercise the actual completion contributor, LSP adapter, and bundled native engine together. */
class TsxCssVarsCompletionIntegrationTest : BasePlatformTestCase() {
    private val descriptor = LightProjectDescriptor()
    override fun getProjectDescriptor() = descriptor
    override fun createTempDirTestFixture() = TempDirTestFixtureImpl()

    fun testRealServerCreatesClassWithoutOpeningStylesheet() = checkClassCreation(".existing {}\n.other {}\n")

    fun testRealServerCreatesClassAsOnlyAutomaticSuggestion() = checkClassCreation("")

    fun testExistingClassMatchSuppressesCreation() = checkClassCreation(".SideLogo {}\n", existingMatch = "SideLogo")

    private fun checkClassCreation(cssText: String, existingMatch: String? = null) {
        com.intellij.testFramework.TestModeFlags.set(com.intellij.codeInsight.editorActions.CompletionAutoPopupHandler.ourTestingAutopopup, true, testRootDisposable)
        val settings = project.service<CrossBreezeSettings>()
        settings.state.enabled = false
        myFixture.tempDirFixture.createFile("tsconfig.json", """{"compilerOptions":{"module":"esnext","moduleResolution":"bundler","jsx":"preserve"},"files":["create.tsx"]}""")
        val css = myFixture.tempDirFixture.createFile("theme.xcss", cssText)
        val marked = "import theme from './theme.xcss';\n/* 😀 */ const value = theme.<caret>;"
        val script = myFixture.tempDirFixture.createFile("create.tsx", marked.replace("<caret>", ""))
        if (!ProjectFileIndex.getInstance(project).isInContent(script)) PsiTestUtil.addContentRoot(module, script.parent)
        val manager = LspClientManager.getInstance(project)
        val received = AtomicBoolean()
        manager.addListener(object : LspClientManagerListener {
            override fun diagnosticsReceived(lspClient: LspClient, file: VirtualFile) {
                if (lspClient.providerClass == CrossBreezeLspIntegrationProvider::class.java && file == script) received.set(true)
            }
        }, testRootDisposable)
        try {
            settings.state.enabled = true
            myFixture.configureFromExistingVirtualFile(script)
            FileEditorManager.getInstance(project).openFile(script, true)
            PlatformTestUtil.waitWithEventsDispatching("No TypeScript analysis", { received.get() }, 20)
            myFixture.editor.caretModel.moveToOffset(marked.indexOf("<caret>"))
            val opened = FileEditorManager.getInstance(project).openFiles.toSet()
            myFixture.completeBasic()
            if (existingMatch != null) {
                myFixture.type("Side")
                PlatformTestUtil.waitWithEventsDispatching("No existing class suggestion", {
                    myFixture.lookupElementStrings?.contains(existingMatch) == true
                }, 15)
                assertFalse("Creation must not compete with an existing class", myFixture.lookupElementStrings!!.contains("Side"))
                myFixture.lookup.currentItem = myFixture.lookup.items.single { it.lookupString == existingMatch }
                myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
                assertEquals(marked.replace("<caret>", existingMatch), myFixture.editor.document.text)
                assertEquals(cssText, com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(css)!!.text)
                assertEquals(opened, FileEditorManager.getInstance(project).openFiles.toSet())
                return
            }
            myFixture.type("missing")
            PlatformTestUtil.waitWithEventsDispatching("No creation suggestion after typing", {
                myFixture.lookupElementStrings?.contains("missing") == true
            }, 15)
            val items = myFixture.lookup.items.filter { it.lookupString == "missing" }
            assertEquals(1, items.size)
            if (cssText.isEmpty()) assertEquals(listOf("missing"), myFixture.lookupElementStrings)
            myFixture.lookup.currentItem = items.single()
            myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
            assertEquals(marked.replace("<caret>", "missing"), myFixture.editor.document.text)
            assertEquals(marked.indexOf("<caret>") + "missing".length, myFixture.editor.caretModel.offset)
            assertEquals(opened, FileEditorManager.getInstance(project).openFiles.toSet())
            val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(css)!!
            assertEquals(cssText + (if (cssText.isEmpty()) "" else "\n") + ".missing {\n}\n", document.text)
            val client = manager.getClients(CrossBreezeLspIntegrationProvider::class.java).single { it.state == LspServerState.Running }
            val position = org.eclipse.lsp4j.Position(1, marked.substringAfter('\n').indexOf("<caret>") + "missing".length)
            val request = XcssCreateClassParams(client.getDocumentIdentifier(script), position, myFixture.editor.document.text)
            val checked = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread(java.util.concurrent.Callable {
                client.sendRequestSync(3000) { (it as CrossBreezeLanguageServer).createClassCandidate(request) }
            })
            PlatformTestUtil.waitWithEventsDispatching("No updated class analysis", { checked.isDone }, 10)
            assertNull("The closed stylesheet edit must reach the server immediately", checked.get())
        } finally {
            settings.state.enabled = false
            manager.stopClients(CrossBreezeLspIntegrationProvider::class.java)
            PlatformTestUtil.waitWithEventsDispatching("CrossBreeze did not stop", {
                manager.getClients(CrossBreezeLspIntegrationProvider::class.java)
                    .none { it.state == LspServerState.Running || it.state == LspServerState.Initializing }
            }, 20)
        }
    }

    fun testRealServerCompletesXVarsAndFiltersLocally() {
        val settings = project.service<CrossBreezeSettings>()
        settings.state.enabled = false
        myFixture.tempDirFixture.createFile("tsconfig.json", """{"compilerOptions":{"module":"esnext","moduleResolution":"bundler","jsx":"preserve"},"files":["component.tsx","xcss-env.d.ts"]}""")
        myFixture.tempDirFixture.createFile("xcss-env.d.ts", """declare module '*.xcss' { const styles: Record<string, string>; export default styles; }""")
        myFixture.tempDirFixture.createFile("theme.xcss", "@vars { --gap = 1px; --grid-columns = 2; --equal-grid-columns = 3; }")
        val marked = "import styles from './theme.xcss';\n/* 😀 */ const view = <div xVars={{ <caret>oldSuffix: '2px' }} />;"
        val script = myFixture.tempDirFixture.createFile("component.tsx", marked.replace("<caret>", ""))
        if (!ProjectFileIndex.getInstance(project).isInContent(script)) PsiTestUtil.addContentRoot(module, script.parent)
        val native = project.service<XcssCompletionSource>()
        var requests = 0
        project.replaceService(XcssCompletionSource::class.java, XcssCompletionSource { parameters ->
            requests++
            native.candidates(parameters)
        }, testRootDisposable)
        val received = AtomicBoolean()
        val manager = LspClientManager.getInstance(project)
        manager.addListener(object : LspClientManagerListener {
            override fun diagnosticsReceived(lspClient: LspClient, file: VirtualFile) {
                if (lspClient.providerClass == CrossBreezeLspIntegrationProvider::class.java && file == script) received.set(true)
            }
        }, testRootDisposable)
        try {
            settings.state.enabled = true
            myFixture.configureFromExistingVirtualFile(script)
            FileEditorManager.getInstance(project).openFile(script, true)
            PlatformTestUtil.waitWithEventsDispatching("No TSX analysis from bundled server", { received.get() }, 20)
            myFixture.editor.caretModel.moveToOffset(marked.indexOf("<caret>"))
            val names = myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
            assertEquals(setOf("gap", "gridColumns", "equalGridColumns"), names.toSet())
            assertEquals(names.size, names.distinct().size)
            assertEquals(1, requests)
            myFixture.type("egc")
            assertEquals(1, requests)
            assertEquals(listOf("equalGridColumns"), myFixture.lookupElementStrings)
            myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
            assertEquals(marked.replace("<caret>oldSuffix", "equalGridColumns"), myFixture.editor.document.text)
        } finally {
            settings.state.enabled = false
            manager.stopClients(CrossBreezeLspIntegrationProvider::class.java)
            PlatformTestUtil.waitWithEventsDispatching("CrossBreeze did not stop", {
                manager.getClients(CrossBreezeLspIntegrationProvider::class.java)
                    .none { it.state == LspServerState.Running || it.state == LspServerState.Initializing }
            }, 20)
        }
    }
}
