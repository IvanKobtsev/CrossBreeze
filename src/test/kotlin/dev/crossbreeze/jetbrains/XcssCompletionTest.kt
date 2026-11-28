package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.lookup.Lookup
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class XcssCompletionTest : BasePlatformTestCase() {
    private var requests = 0
    override fun setUp() {
        super.setUp()
        // Keep the native server stopped; exercise the actual contributor with a fake transport.
        project.getService(CrossBreezeSettings::class.java).state.enabled = false
        project.replaceService(XcssCallableCompletionSource::class.java, object : XcssCallableCompletionSource() {
            override fun names(parameters: CompletionParameters): List<String> {
                requests++
                return listOf("equalGridColumns", "grid", "gridColumns", "theme.equalGridColumns", "other.equalGridColumns", "paint")
            }
        }, testRootDisposable)
    }

    private fun complete(text: String): List<String> {
        project.getService(CrossBreezeSettings::class.java).state.enabled = false
        myFixture.configureByText("completion.xcss", text)
        project.getService(CrossBreezeSettings::class.java).state.enabled = true
        return myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
    }

    fun testFuzzyMatchingAndRanking() {
        val names = complete(".a { @:Grid<caret>; }")
        assertTrue("equalGridColumns" in names)
        assertTrue(names.indexOf("grid") < names.indexOf("gridColumns"))
        assertTrue(names.indexOf("gridColumns") < names.indexOf("equalGridColumns"))
        assertFalse("paint" in names)
    }

    fun testContinuingLookupDoesNotRequestCandidatesAgain() {
        complete(".a { @:<caret>; }")
        assertEquals(1, requests)
        myFixture.type("egc")
        assertEquals(1, requests)
        assertTrue(myFixture.lookupElementStrings.orEmpty().contains("equalGridColumns"))
    }

    fun testQualifiedNames() {
        val names = complete(".a { @:theme.egc<caret>(); }")
        assertEquals(listOf("theme.equalGridColumns"), names)
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        myFixture.checkResult(".a { @:theme.equalGridColumns<caret>(); }")
    }

    fun testMidWordInsertionPreservesArguments() {
        complete(".a { @:eg<caret>c(2); }")
        myFixture.lookup.currentItem = myFixture.lookupElements!!.first { it.lookupString == "equalGridColumns" }
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        myFixture.checkResult(".a { @:equalGridColumns<caret>(2); }")
    }

    fun testAtRulesAreLocalAndDeduplicated() {
        val names = complete("@<caret>")
        for (name in listOf("media", "supports", "container", "keyframes", "page", "top-left", "font-face", "vars", "provided", "variants", "injection", "function", "util", "import", "content", "raw")) assertTrue(name, name in names)
        assertEquals(names.size, names.distinct().size)
        assertEquals(0, requests)
    }

    fun testNestedAtRuleAndMidWordReplacement() {
        complete("@media screen { @supp<caret>orts (display: grid) {} }")
        myFixture.lookup.currentItem = myFixture.lookupElements!!.first { it.lookupString == "supports" }
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        myFixture.checkResult("@media screen { @supports<caret> (display: grid) {} }")
    }

    fun testOpaqueAndValueAtRuleContexts() {
        for (source in listOf("/* @:| */", "// @:|\n", ".a { content: '@:|'; }", ".a { background: url(@:|); }", "@raw { @:| }", "@raw { { @| } }", ".a { color: @|; }", ".a { x: calc(@|); }")) {
            val offset = source.indexOf('|')
            assertNull(source, XcssCompletionContext.at(source.replace("|", ""), offset))
        }
    }

    fun testMatcherClonesForNewPrefixesAndChoosesTightestSpan() {
        val matcher = XcssPrefixMatcher("")
        assertTrue(matcher.cloneWithPrefix("egc").prefixMatches("equalGridColumns"))
        assertFalse(matcher.cloneWithPrefix("theme.egc").prefixMatches("other.equalGridColumns"))
        assertNull(XcssFuzzy.rank("xyz", "equalGridColumns"))
        assertEquals(0, XcssFuzzy.rank("ab", "a___ab")!!.gaps)
    }
}
