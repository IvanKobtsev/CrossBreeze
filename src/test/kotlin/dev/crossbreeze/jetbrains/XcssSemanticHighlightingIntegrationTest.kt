package dev.crossbreeze.jetbrains

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Callable
import java.util.concurrent.atomic.AtomicInteger

/** Real LSP transport, refresh callbacks, native analysis and editor markup together. */
class XcssSemanticHighlightingIntegrationTest : BasePlatformTestCase() {
    private val descriptor = LightProjectDescriptor()
    override fun getProjectDescriptor() = descriptor
    override fun createTempDirTestFixture() = TempDirTestFixtureImpl()

    fun testLiveTsxUpdatesAndSavingKeepExistingColors() = checkLiveUpdates("tsx")
    fun testLiveTsUpdatesAndSavingKeepExistingColors() = checkLiveUpdates("ts")

    private fun checkLiveUpdates(extension: String) {
        val settings = project.service<CrossBreezeSettings>()
        settings.state.enabled = false
        myFixture.tempDirFixture.createFile("tsconfig.json", """{"compilerOptions":{"module":"esnext","moduleResolution":"bundler","jsx":"preserve"},"files":["app.$extension"]}""")
        val style = myFixture.tempDirFixture.createFile("theme.xcss", ".other { color: red; }")
        val source = "import styles from './theme.xcss';\nconst view = " +
            if (extension == "tsx") "<div xClass={styles.hello} />;" else "styles.hello;"
        val script = myFixture.tempDirFixture.createFile("app.$extension", source)
        if (!ProjectFileIndex.getInstance(project).isInContent(script)) PsiTestUtil.addContentRoot(module, script.parent)
        val editors = FileEditorManager.getInstance(project)
        val documents = FileDocumentManager.getInstance()
        val manager = LspClientManager.getInstance(project)
        val highlighting = project.service<XcssSemanticHighlighting>()
        val originalSource = highlighting.tokenSource
        val completed = AtomicInteger()
        highlighting.tokenSource = { file, text -> originalSource(file, text).also { completed.incrementAndGet() } }
        fun marks(document: Document) = DocumentMarkupModel.forDocument(document, project, true).allHighlighters.toList()
        fun waitFor(message: String, condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching(message, condition, 20)
        try {
            settings.state.enabled = true
            myFixture.configureFromExistingVirtualFile(script)
            editors.openFile(script, true)
            editors.openFile(style, false)
            val ts = documents.getDocument(script)!!
            val css = documents.getDocument(style)!!
            waitFor("No initial TSX import highlighting") { marks(ts).any { it.textAttributesKey == XcssColors.TS_IMPORT } }
            waitFor("No initial XCSS selector highlighting") { marks(css).any { it.textAttributesKey == XcssColors.CLASS } }
            assertFalse(marks(ts).any { it.textAttributesKey == XcssColors.TS_CLASS_MEMBER })

            WriteCommandAction.runWriteCommandAction(project) { css.setText(".hello { color: red; }") }
            // No TSX edit or save: the server's refresh must reach our renderer.
            waitFor("Unsaved XCSS edit did not update TSX") { marks(ts).any { it.textAttributesKey == XcssColors.TS_CLASS_MEMBER } }
            val member = marks(ts).single { it.textAttributesKey == XcssColors.TS_CLASS_MEMBER }
            assertEquals("hello", ts.text.substring(member.startOffset, member.endOffset))

            val shifted = "// 😀 buffered source snapshot\n$source"
            val requested = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread(Callable {
                runBlocking { originalSource(script, shifted) }
            })
            waitFor("Source-snapshot token request did not complete") { requested.isDone }
            val suppliedDocument = com.intellij.openapi.editor.EditorFactory.getInstance().createDocument(shifted)
            val decoded = decodeXcssSemanticTokens(suppliedDocument, requested.get()!!.data, XcssColors.semantic.keys.toList())!!
            assertTrue("Actual LSP serialization must preserve sourceText", decoded.all { it.start >= shifted.indexOf('\n') + 1 })

            WriteCommandAction.runWriteCommandAction(project) { ts.insertString(ts.textLength, "\n") }
            val previousCount = completed.get()
            documents.saveDocument(ts)
            waitFor("Save did not refresh semantic tokens") {
                assertTrue("Saving must retain the existing member color", member.isValid)
                completed.get() > previousCount
            }
            assertSame(member, marks(ts).single { it.textAttributesKey == XcssColors.TS_CLASS_MEMBER })

            WriteCommandAction.runWriteCommandAction(project) { css.setText(".renamed { color: blue; }") }
            waitFor("Renaming the class did not remove the TSX member highlight") { marks(ts).none { it.textAttributesKey == XcssColors.TS_CLASS_MEMBER } }
        } finally {
            highlighting.tokenSource = originalSource
            settings.state.enabled = false
            highlighting.refresh()
            manager.stopClients(CrossBreezeLspIntegrationProvider::class.java)
            waitFor("CrossBreeze did not stop") {
                manager.getClients(CrossBreezeLspIntegrationProvider::class.java)
                    .none { it.state == LspServerState.Running || it.state == LspServerState.Initializing }
            }
        }
    }

}
