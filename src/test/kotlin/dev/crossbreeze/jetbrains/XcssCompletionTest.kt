package dev.crossbreeze.jetbrains

import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.lookup.Lookup
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class XcssCompletionTest : BasePlatformTestCase() {
    private var requests = 0
    private var references = listOf("--gap", "--gridColumns", "--equalGridColumns")
    override fun setUp() {
        super.setUp()
        // Keep the native server stopped; exercise the actual contributor with a fake transport.
        project.getService(CrossBreezeSettings::class.java).state.enabled = false
        project.replaceService(XcssCompletionSource::class.java, object : XcssCompletionSource {
            override fun candidates(parameters: CompletionParameters): List<XcssCompletionCandidate> {
                requests++
                val text = parameters.editor.document.charsSequence
                val completion = XcssCompletionContext.at(text, parameters.offset)!!
                var end = parameters.offset
                while (end < text.length && (text[end].isLetterOrDigit() || text[end] in "_-.$" || text[end].code >= 128)) end++
                val names = if (completion.kind == XcssCompletionKind.REFERENCE) references else
                    listOf("equalGridColumns", "grid", "gridColumns", "theme.equalGridColumns", "other.equalGridColumns", "paint")
                return names.map { name -> XcssCompletionCandidate(name,
                    if (name.startsWith('$')) org.eclipse.lsp4j.CompletionItemKind.Constant else org.eclipse.lsp4j.CompletionItemKind.Variable,
                    completion.start, end, name.replace("+", "\\2b ")) }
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

    fun testImportantCompletionIsLocalAndReplacesSuffix() {
        for (source in listOf(".a { color: red !<caret>; }", ".a { color: red !im<caret>portant; }", ".a { color: red ! im<caret>; }", ".a { --custom: var(--color) !<caret>; }")) {
            assertEquals(listOf("important"), complete(source))
            myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
            myFixture.checkResult(source.replace("im<caret>portant", "important<caret>").replace("im<caret>", "important<caret>").replace("!<caret>", "!important<caret>"))
        }
        assertEquals(0, requests)
    }

    fun testImportantCompletionSkipsNonDeclarationContexts() {
        for (source in listOf("/* !| */", "// !|\n", ".a { content: '!|'; }", ".a { color: red /* !| */; }",
            ".a { width: calc(1px !|); }", "@raw { color: red !|; }", "@vars { --a: color = red !|; }",
            ".a!| {}", ".a:hover!| {}", "@media (color: red !|) {}", ".a { color: !|; }", ".a { color: red !important !|; }")) {
            assertNull(source, XcssCompletionContext.at(source.replace("|", ""), source.indexOf('|')))
        }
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

    fun testVariableFuzzyLookupFiltersLocallyAndPreservesFallback() {
        val names = complete(".a { width: var(--<caret>suffix, red); }")
        assertTrue("--equalGridColumns" in names)
        assertEquals(1, requests)
        myFixture.type("egc")
        assertEquals(1, requests)
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        myFixture.checkResult(".a { width: var(--equalGridColumns<caret>, red); }")
    }

    fun testEmptyVarArgumentAndBareVariable() {
        for (source in listOf(".a { width: var(<caret>, red); }", ".a { width: --<caret>; }")) {
            assertTrue("--gap" in complete(source))
            myFixture.lookup.currentItem = myFixture.lookupElements!!.first { it.lookupString == "--gap" }
            myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
            myFixture.checkResult(if (source.contains("var(")) ".a { width: var(--gap<caret>, red); }" else ".a { width: --gap<caret>; }")
        }
    }

    fun testDollarReferencesReplaceSigilAndSuffixAfterTyping() {
        references = listOf("\$base", "\$equalGridColumns")
        complete("@util paint(\$amount: length) { width: calc(\$<caret>old + 1px); }")
        myFixture.type("egc")
        assertEquals(1, requests)
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        myFixture.checkResult("@util paint(\$amount: length) { width: calc(\$equalGridColumns<caret> + 1px); }")
    }

    fun testReferenceUsesEscapedInsertionAndUtf16Offsets() {
        references = listOf("--a+b", "--gap")
        complete(".a { /* 😀 */ width: var(ab<caret>suffix, red); }")
        myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR)
        myFixture.checkResult(".a { /* 😀 */ width: var(--a\\2b b<caret>, red); }")
    }

    fun testReferenceContextRecognizesEscapesAndSkipsOpaqueInput() {
        val source = ".a { width: --g\\61 p; }"
        assertEquals("--g\\61 ", XcssCompletionContext.at(source, source.indexOf("p;"))!!.prefix)
        for (marked in listOf("/* --| */", "// \$|\n", ".a { color: '\$|'; }", ".a { background: url(var(|)); }", "@raw { color: --|; }")) {
            assertNull(marked, XcssCompletionContext.at(marked.replace("|", ""), marked.indexOf('|')))
        }
        assertTrue(XcssPrefixMatcher("--g\\61 ", false).prefixMatches("--gap"))
        assertEquals(0, XcssFuzzy.rank("\$base", "\$base", false)!!.category)
    }
}
