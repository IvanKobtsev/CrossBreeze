package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.lookup.Lookup
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import org.eclipse.lsp4j.CompletionItemKind

class TsxCssVarsCompletionTest : BasePlatformTestCase() {
    private var requests = 0
    private val imports = "import { cssVars } from './theme.xcss';\n"

    override fun setUp() {
        super.setUp()
        project.service<CrossBreezeSettings>().state.enabled = false
        myFixture.addFileToProject("theme.xcss", "@vars { --gap = 1px; --grid-columns = 2; --equal-grid-columns = 3; }")
        project.replaceService(XcssCompletionSource::class.java, XcssCompletionSource { parameters ->
            requests++
            val text = parameters.editor.document.charsSequence
            var start = parameters.offset
            var end = parameters.offset
            fun name(c: Char) = c.isLetterOrDigit() || c in "_$"
            while (start > 0 && name(text[start - 1])) start--
            while (end < text.length && name(text[end])) end++
            listOf("gap", "grid", "gridColumns", "equalGridColumns", "paint").map {
                XcssCompletionCandidate(it, CompletionItemKind.Variable, start, end, it)
            }
        }, testRootDisposable)
    }

    private fun complete(source: String, enabled: Boolean = true): List<String> {
        project.service<CrossBreezeSettings>().state.enabled = false
        myFixture.configureByText("component.tsx", source)
        project.service<CrossBreezeSettings>().state.enabled = enabled
        return myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
    }

    fun testXVarsComputedKeyUsesFuzzyRanking() {
        val names = complete(imports + "const view = <div xVars={{ [cssVars.Grid<caret>]: '2px' }} />;")
        assertEquals(1, requests)
        assertEquals(listOf("grid", "gridColumns", "equalGridColumns"), names)
    }

    fun testEmptyMemberFiltersLocallyAndReplacesSuffix() {
        complete(imports + "const view = <div xVars={{ [cssVars.<caret>oldName]: '2px' }} />;")
        assertEquals(1, requests)
        myFixture.type("egc")
        assertEquals(1, requests)
        assertEquals(listOf("equalGridColumns"), myFixture.lookupElementStrings)
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        myFixture.checkResult(imports + "const view = <div xVars={{ [cssVars.equalGridColumns<caret>]: '2px' }} />;")
    }

    fun testAliasedImportAndUnicodeBeforeMember() {
        val source = "import { cssVars as vars } from './theme.xcss';\n/* 😀 */ const view = <div xVars={{ [vars.eg<caret>c]: '2px', color: 'red' }} />;"
        assertEquals(listOf("equalGridColumns"), complete(source))
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        myFixture.checkResult(source.replace("eg<caret>c", "equalGridColumns<caret>"))
    }

    fun testCssVarsMemberOutsideJsxUsesSameLookup() {
        assertEquals(listOf("equalGridColumns"), complete(imports + "const key = cssVars.egc<caret>;"))
    }

    fun testOtherReceiversAndShadowedImportsKeepNativeCompletion() {
        for (source in listOf(
            "const cssVars = { ownMember: 1 }; cssVars.<caret>;",
            "import { cssVars } from './ordinary'; cssVars.<caret>;",
            "import { styles as cssVars } from './theme.xcss'; cssVars.<caret>;",
            imports + "function local(cssVars: { ownMember: number }) { cssVars.<caret>; }",
            imports + "const obj = { cssVars: { ownMember: 1 } }; obj.cssVars.<caret>;",
            imports + "// cssVars.<caret>\n",
            imports + "const text = 'cssVars.<caret>';",
        )) {
            val names = complete(source)
            assertEquals(source, 0, requests)
            assertFalse(source, "equalGridColumns" in names)
        }
    }

    fun testDisabledPluginDoesNotRequestCandidates() {
        complete(imports + "const view = <div xVars={{ [cssVars.<caret>]: '2px' }} />;", enabled = false)
        assertEquals(0, requests)
    }
}
