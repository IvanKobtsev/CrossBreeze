package dev.crossbreeze.jetbrains

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class XcssSuppressionTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        project.getService(CrossBreezeSettings::class.java).state.enabled = false
    }

    private fun suppress(code: String, offset: Int) {
        val action = XcssSuppressAction(code, offset, myFixture.editor.document.modificationStamp)
        assertTrue(action.isAvailable(project, myFixture.editor, myFixture.file))
        myFixture.launchAction(action)
    }

    fun testSuppressesDiagnosticLineEvenWhenCaretIsElsewhere() {
        myFixture.configureByText("test.xcss", "<caret>.a {\n\t  @:missing();\n}\n")
        suppress("XC-212", myFixture.editor.document.text.indexOf("missing"))
        myFixture.checkResult("<caret>.a {\n\t  // @xcss-ignore XC-212\n\t  @:missing();\n}\n")
    }

    fun testSuppressionOnFirstLine() {
        myFixture.configureByText("test.xcss", "@medai screen;")
        suppress("XC-505", 0)
        assertEquals("// @xcss-ignore XC-505\n@medai screen;", myFixture.editor.document.text)
    }

    fun testMergesCodesWithoutDisablingExistingSuppression() {
        myFixture.configureByText("test.xcss", ".a {\n  // @xcss-ignore xc-303\n  @:f(red);\n}")
        suppress("XC-302", myFixture.editor.document.text.indexOf("@:f"))
        assertEquals(".a {\n  // @xcss-ignore xc-303, XC-302\n  @:f(red);\n}", myFixture.editor.document.text)
        suppress("XC-303", myFixture.editor.document.text.indexOf("@:f"))
        assertEquals(1, Regex("xc-303", RegexOption.IGNORE_CASE).findAll(myFixture.editor.document.text).count())
    }

    fun testStaleActionIsUnavailable() {
        myFixture.configureByText("test.xcss", "bogus;")
        val action = XcssSuppressAction("XC-105", 0, myFixture.editor.document.modificationStamp - 1)
        assertFalse(action.isAvailable(project, myFixture.editor, myFixture.file))
    }

    fun testDoesNotOfferXcssCommentsInTypescript() {
        myFixture.configureByText("test.ts", "styles.missing;")
        val action = XcssSuppressAction("XC-001", 0, myFixture.editor.document.modificationStamp)
        assertFalse(action.isAvailable(project, myFixture.editor, myFixture.file))
    }
}
