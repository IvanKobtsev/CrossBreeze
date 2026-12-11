package dev.crossbreeze.jetbrains

import com.google.gson.Gson
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.SemanticTokens
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue

class XcssSemanticHighlightingTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        // These tests drive a fake token source. Deferred editor-open callbacks
        // must not start a real server when the test re-enables highlighting.
        ExtensionTestUtil.maskExtensions(LspIntegrationProvider.EP_NAME, emptyList(), testRootDisposable)
    }

    private val classType = XcssColors.semantic.keys.indexOf("class")
    private fun tokens(length: Int = 6) = SemanticTokens(listOf(0, 1, length, classType, 0))
    private fun waitFor(message: String, condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching(message, condition, 10)

    fun testClassAttributesAreActuallyRendered() {
        project.service<CrossBreezeSettings>().state.enabled = false
        myFixture.configureByText("DashboardPage.xcss", ".DashboardPage {\n  height: 100%;\n  width: 100%;\n}\n")
        val editor = myFixture.editor as com.intellij.openapi.editor.ex.EditorEx
        val scheme = com.intellij.openapi.editor.colors.impl.EditorColorsSchemeImpl(
            com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme
        )
        val color = java.awt.Color(17, 213, 71)
        scheme.setAttributes(XcssColors.CLASS, com.intellij.openapi.editor.markup.TextAttributes(color, null, null, null, 0))
        editor.colorsScheme = scheme
        val highlights = XcssSemanticHighlightSet(project, editor.document)
        try {
            highlights.apply(listOf(XcssSemanticRange(1, 14, XcssColors.CLASS)))
            myFixture.doHighlighting()
            val rendered = com.intellij.openapi.editor.impl.view.IterationState(editor, 1, 14, null, false, false, false, false)
            assertEquals("Class range must affect the colors painted by the editor", color, rendered.mergedAttributes.foregroundColor)
        } finally {
            highlights.dispose()
        }
    }

    fun testClassFallbackMatchesPlatformHighlightingInDarkScheme() {
        project.service<CrossBreezeSettings>().state.enabled = false
        myFixture.configureByText("DashboardPage.xcss", ".DashboardPage {\n  height: 100%;\n  width: 100%;\n}\n")
        val editor = myFixture.editor as com.intellij.openapi.editor.ex.EditorEx
        val manager = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
        editor.colorsScheme = manager.getScheme("Dark") ?: manager.getScheme("Darcula") ?: manager.globalScheme
        val info = com.intellij.codeInsight.daemon.impl.HighlightInfo.newHighlightInfo(com.intellij.codeInsight.daemon.impl.HighlightInfoType.INFORMATION)
            .range(1, 14).textAttributes(XcssColors.CLASS).severity(com.intellij.lang.annotation.HighlightSeverity.TEXT_ATTRIBUTES).createUnconditionally()
        com.intellij.codeInsight.daemon.impl.UpdateHighlightersUtil.setHighlightersToEditor(project, editor.document, 0, editor.document.textLength, listOf(info), editor.colorsScheme, 7311)
        fun rendered() = com.intellij.openapi.editor.impl.view.IterationState(editor, 1, 14, null, false, false, false, false).mergedAttributes
        val platformColor = rendered().foregroundColor
        assertNotNull(platformColor)
        com.intellij.codeInsight.daemon.impl.UpdateHighlightersUtil.setHighlightersToEditor(project, editor.document, 0, editor.document.textLength, emptyList(), editor.colorsScheme, 7311)
        val highlights = XcssSemanticHighlightSet(project, editor.document)
        try {
            highlights.apply(listOf(XcssSemanticRange(1, 14, XcssColors.CLASS)))
            assertEquals("Class fallback colors must match the former platform renderer", platformColor, rendered().foregroundColor)
        } finally {
            highlights.dispose()
        }
    }

    fun testClassDefaultsAreVisibleInTheDarkTheme() {
        val manager = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance()
        val scheme = manager.getScheme("Dark") ?: manager.getScheme("Darcula") ?: manager.globalScheme
        for (key in listOf(XcssColors.CLASS, XcssColors.TS_CLASS_MEMBER)) {
            val foreground = scheme.getAttributes(key)?.foregroundColor
            assertNotNull("${key.externalName} needs a default class color", foreground)
            assertFalse("${key.externalName} must not disappear into ordinary text in ${scheme.name}", foreground == scheme.defaultForeground)
        }
    }

    fun testRangesAreReusedAndOnlyOwnedHighlightsAreRemoved() {
        val document = EditorFactory.getInstance().createDocument(".button { color: red; }")
        val highlights = XcssSemanticHighlightSet(project, document)
        val range = XcssSemanticRange(1, 7, XcssColors.CLASS)
        val markup = DocumentMarkupModel.forDocument(document, project, true)
        val unrelated = markup.addRangeHighlighter(0, 1, 100, null, com.intellij.openapi.editor.markup.HighlighterTargetArea.EXACT_RANGE)
        val split = EditorFactory.getInstance().createEditor(document, project)
        try {
            assertSame(markup, DocumentMarkupModel.forDocument(split.document, project, true))
            highlights.apply(listOf(range))
            val original = highlights.highlighters.single()
            highlights.apply(listOf(range))
            assertSame(original, highlights.highlighters.single())
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "\n") }
            highlights.apply(listOf(range.copy(start = 2, end = 8)))
            assertSame("Range markers track edits without replacing unaffected colors", original, highlights.highlighters.single())
            highlights.apply(emptyList())
            assertFalse(original.isValid)
            assertEmpty(highlights.highlighters)
            assertTrue("Other highlighting must survive", unrelated.isValid)
        } finally {
            highlights.dispose()
            markup.removeHighlighter(unrelated)
            EditorFactory.getInstance().releaseEditor(split)
        }
    }

    fun testDecoderUsesUtf16AndRejectsMalformedResults() {
        val document = EditorFactory.getInstance().createDocument("😀.button\n.other")
        val legend = listOf("class", "unrecognized")
        val decoded = decodeXcssSemanticTokens(document, listOf(0, 3, 6, 0, 1, 1, 1, 5, 0, 0), legend)!!
        assertEquals(listOf("button", "other"), decoded.map { document.text.substring(it.start, it.end) })
        assertEmpty(decodeXcssSemanticTokens(document, emptyList(), legend)!!)
        assertEmpty(decodeXcssSemanticTokens(document, listOf(0, 3, 6, 1, 0), legend)!!)
        for (invalid in listOf(listOf(0), listOf(0, 3, 7, 0, 0), listOf(2, 0, 1, 0, 0), listOf(0, -1, 1, 0, 0), listOf(0, 3, 1, 2, 0))) {
            assertNull(decodeXcssSemanticTokens(document, invalid, legend))
        }
    }

    fun testSourceSnapshotIsSerializedInSemanticRequest() {
        val params = XcssSemanticTokensParams(TextDocumentIdentifier("file:///test.xcss"), ".button {}")
        val json = com.google.gson.JsonParser.parseString(Gson().toJson(params)).asJsonObject
        assertEquals(".button {}", json["sourceText"].asString)
        assertEquals("file:///test.xcss", json["textDocument"].asJsonObject["uri"].asString)
    }

    fun testRefreshAcknowledgesWithoutCallingThePlatformClearingHandler() {
        val handler = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(LspServerNotificationsHandler::class.java)) { _, method, _ ->
            error("Unexpected platform callback: ${method.name}")
        } as LspServerNotificationsHandler
        val client = CrossBreezeDescriptor(project, Path.of(".")).createLsp4jClient(handler)
        assertTrue(client.refreshSemanticTokens().isDone)
    }

    private class Request(val text: String) {
        val reply = CompletableDeferred<SemanticTokens?>()
    }

    private fun withHighlighting(test: (XcssSemanticHighlighting, LinkedBlockingQueue<Request>) -> Unit) {
        val settings = project.service<CrossBreezeSettings>()
        settings.state.enabled = false
        val file = myFixture.configureByText("stable.xcss", ".button { color: red; }").virtualFile
        FileEditorManager.getInstance(project).openFile(file, true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = XcssSemanticHighlighting(project, scope)
        val requests = LinkedBlockingQueue<Request>()
        val all = java.util.concurrent.CopyOnWriteArrayList<Request>()
        service.tokenSource = { _, text ->
            val request = Request(text)
            all.add(request)
            requests.add(request)
            // Deliberately allow an old request to complete after it was cancelled.
            withContext(NonCancellable) { request.reply.await() }
        }
        settings.state.enabled = true
        service.serverInitialized(InitializeResult(ServerCapabilities()))
        try {
            test(service, requests)
        } finally {
            settings.state.enabled = false
            Disposer.dispose(service)
            all.forEach { it.reply.complete(null) }
            scope.cancel()
        }
    }

    private fun next(requests: LinkedBlockingQueue<Request>): Request {
        waitFor("No semantic request") { requests.isNotEmpty() }
        return requests.remove()
    }

    private fun highlights() = DocumentMarkupModel.forDocument(myFixture.editor.document, project, true)
        .allHighlighters.filter { it.textAttributesKey == XcssColors.CLASS }

    fun testDelayedAndFailedRefreshesKeepColorsUntilSuccessfulReplacement() = withHighlighting { service, requests ->
        next(requests).reply.complete(tokens())
        waitFor("Initial colors not applied") { highlights().size == 1 }
        val original = highlights().single()
        service.refresh()
        val delayed = next(requests)
        assertSame(original, highlights().single())
        delayed.reply.completeExceptionally(IllegalStateException("Transient server failure"))
        val retry = next(requests)
        assertSame(original, highlights().single())
        retry.reply.complete(SemanticTokens(listOf(0, 5000, 1, classType, 0)))
        val malformedRetry = next(requests)
        assertSame(original, highlights().single())
        malformedRetry.reply.complete(tokens())
        service.refresh()
        val empty = next(requests)
        assertSame(original, highlights().single())
        empty.reply.complete(SemanticTokens(emptyList()))
        waitFor("Successful empty response did not clear obsolete colors") { highlights().isEmpty() }
    }

    fun testCancelledServerResponseRetriesWithoutAnotherEditorEvent() = withHighlighting { _, requests ->
        next(requests).reply.cancel(CancellationException("Server cancelled the initial token request"))
        next(requests).reply.complete(tokens())
        waitFor("A cancelled server response must not permanently disable class highlighting") { highlights().size == 1 }
    }

    fun testOlderResponsesCannotOverwriteEditsOrRestartedSessions() = withHighlighting { service, requests ->
        next(requests).reply.complete(tokens())
        waitFor("Initial colors not applied") { highlights().size == 1 }
        service.refresh()
        val old = next(requests)
        WriteCommandAction.runWriteCommandAction(project) { myFixture.editor.document.replaceString(1, 7, "changed") }
        val edited = next(requests)
        assertEquals(".changed { color: red; }", edited.text)
        edited.reply.complete(tokens(7))
        waitFor("New colors not applied") { highlights().singleOrNull()?.endOffset == 8 }
        old.reply.complete(SemanticTokens(emptyList()))
        service.refresh()
        val priorSession = next(requests)
        assertEquals(8, highlights().single().endOffset)
        service.serverStopped()
        service.serverInitialized(InitializeResult(ServerCapabilities()))
        val restarted = next(requests)
        priorSession.reply.complete(SemanticTokens(emptyList()))
        assertEquals(8, highlights().single().endOffset)
        restarted.reply.complete(SemanticTokens(emptyList()))
        waitFor("Restart response not applied") { highlights().isEmpty() }
    }

    fun testClosingAndDisablingRemoveOwnedHighlights() = withHighlighting { service, requests ->
        next(requests).reply.complete(tokens())
        waitFor("Initial colors not applied") { highlights().size == 1 }
        project.service<CrossBreezeSettings>().state.enabled = false
        service.refresh()
        waitFor("Disabling did not clear colors") { highlights().isEmpty() }
        project.service<CrossBreezeSettings>().state.enabled = true
        service.refresh()
        next(requests).reply.complete(tokens())
        waitFor("Re-enabling did not restore colors") { highlights().size == 1 }
        service.refresh()
        val closing = next(requests)
        FileEditorManager.getInstance(project).closeFile(myFixture.file.virtualFile)
        closing.reply.complete(tokens())
        waitFor("Closing did not clear colors") { highlights().isEmpty() }
    }

    fun testRapidEditsAreCoalescedIntoTheLatestSnapshot() = withHighlighting { _, requests ->
        next(requests).reply.complete(tokens())
        waitFor("Initial colors not applied") { highlights().size == 1 }
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.replaceString(1, 7, "first")
            document.replaceString(1, 6, "second")
            document.replaceString(1, 7, "latest")
        }
        val latest = next(requests)
        assertEquals(".latest { color: red; }", latest.text)
        assertTrue("Typing bursts should create one request", requests.isEmpty())
        latest.reply.complete(tokens())
    }
}
