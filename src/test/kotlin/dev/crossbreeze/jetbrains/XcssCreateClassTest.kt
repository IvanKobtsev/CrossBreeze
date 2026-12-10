package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.lookup.Lookup
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

class XcssCreateClassTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        project.service<CrossBreezeSettings>().state.enabled = false
    }

    private fun configure(marked: String = "import s from './theme.xcss'; s.miss<caret>ing;", css: String = ".existing {}\n"): XcssCreateClassCandidate {
        val target = myFixture.addFileToProject("theme.xcss", css).virtualFile
        myFixture.configureByText("app.ts", marked)
        val document = myFixture.editor.document
        val start = document.text.lastIndexOf("missing")
        val value = XcssCreateClassCandidate("missing", document.text, target.url, css,
            Range(Position(0, start), Position(0, start + "missing".length)))
        project.replaceService(XcssCreateClassSource::class.java, XcssCreateClassSource { _, editor, _ ->
            value.takeIf { editor.document.text == it.sourceText && FileDocumentManager.getInstance().getDocument(target)?.text == css }
        }, testRootDisposable)
        project.service<CrossBreezeSettings>().state.enabled = true
        return value
    }

    private fun target(candidate: XcssCreateClassCandidate) = FileDocumentManager.getInstance().getDocument(
        com.intellij.openapi.vfs.VirtualFileManager.getInstance().findFileByUrl(candidate.targetUri)!!)!!

    fun testCompletionCreatesOnceWithoutChangingCaretOrOpeningModule() {
        val candidate = configure()
        val editor = myFixture.editor
        val caret = editor.caretModel.offset
        val openFiles = FileEditorManager.getInstance(project).openFiles.toSet()
        val items = myFixture.completeBasic().orEmpty().filter { it.lookupString == "missing" }
        assertEquals(1, items.size)
        assertNotNull(myFixture.lookup)
        myFixture.lookup.currentItem = items.single()
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        assertEquals(candidate.sourceText, editor.document.text)
        assertEquals(caret, editor.caretModel.offset)
        assertEquals(openFiles, FileEditorManager.getInstance(project).openFiles.toSet())
        assertEquals(".existing {}\n\n.missing {\n}\n", target(candidate).text)
        assertFalse(XcssClassCreation.apply(project, editor, candidate))
    }

    fun testIntentionCreatesEmptyModuleAndPreservesSelection() {
        val candidate = configure(css = "")
        val editor = myFixture.editor
        editor.selectionModel.setSelection(0, 6)
        val caret = editor.caretModel.offset
        val action = XcssCreateClassIntention()
        assertTrue(action.isAvailable(project, editor, myFixture.file))
        action.invoke(project, editor, myFixture.file)
        PlatformTestUtil.waitWithEventsDispatching("Class was not created", { target(candidate).text.isNotEmpty() }, 10)
        assertEquals(".missing {\n}\n", target(candidate).text)
        assertEquals(candidate.sourceText, editor.document.text)
        assertEquals(caret, editor.caretModel.offset)
        assertEquals(0, editor.selectionModel.selectionStart)
        assertEquals(6, editor.selectionModel.selectionEnd)
    }

    fun testStaleSourceAndUnsavedTargetArePreserved() {
        val candidate = configure()
        val target = target(candidate)
        WriteCommandAction.runWriteCommandAction(project) { target.insertString(0, "/* unsaved */\n") }
        assertFalse(XcssClassCreation.apply(project, myFixture.editor, candidate))
        assertEquals("/* unsaved */\n.existing {}\n", target.text)
        WriteCommandAction.runWriteCommandAction(project) { myFixture.editor.document.insertString(0, " ") }
        assertFalse(XcssClassCreation.apply(project, myFixture.editor, candidate))
    }

    fun testCreationCanBeUndoneAndRedoneFromSource() {
        val candidate = configure()
        assertTrue(XcssClassCreation.apply(project, myFixture.editor, candidate))
        val fileEditor = FileEditorManager.getInstance(project).selectedEditor
        val undo = UndoManager.getInstance(project)
        assertTrue(undo.isUndoAvailable(fileEditor))
        undo.undo(fileEditor)
        assertEquals(candidate.targetText, target(candidate).text)
        undo.redo(fileEditor)
        assertEquals(".existing {}\n\n.missing {\n}\n", target(candidate).text)
        assertEquals(candidate.sourceText, myFixture.editor.document.text)
    }

    fun testMatchingUnsavedTargetAndCrLfSnapshotArePreserved() {
        val candidate = configure()
        val document = target(candidate)
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "/* unsaved */\n") }
        val current = candidate.copy(targetText = document.text.replace("\n", "\r\n"))
        assertTrue(XcssClassCreation.apply(project, myFixture.editor, current))
        assertEquals("/* unsaved */\n.existing {}\n\n.missing {\n}\n", document.text)
        assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
    }

    fun testChangedConfigurationAndReadOnlyTargetPreventCreation() {
        val candidate = configure()
        val config = myFixture.addFileToProject("xcss.config.json", "{}")
        val guarded = candidate.copy(configs = listOf(XcssCreateClassConfig(config.virtualFile.url, null)))
        assertFalse(XcssClassCreation.apply(project, myFixture.editor, guarded))
        val targetFile = com.intellij.openapi.vfs.VirtualFileManager.getInstance().findFileByUrl(candidate.targetUri)!!
        WriteCommandAction.runWriteCommandAction(project) { targetFile.isWritable = false }
        try {
            assertFalse(XcssClassCreation.apply(project, myFixture.editor, candidate))
            assertEquals(candidate.targetText, target(candidate).text)
        } finally { WriteCommandAction.runWriteCommandAction(project) { targetFile.isWritable = true } }
    }
}
