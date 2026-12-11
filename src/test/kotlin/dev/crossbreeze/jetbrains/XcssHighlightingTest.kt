package dev.crossbreeze.jetbrains

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class XcssHighlightingTest : BasePlatformTestCase() {
    fun testImportantHighlightingAndRestart() {
        val text = ".a { color: red!important; width: 1px ! IMPORTANT; content: '!important'; /* !important */ // !important\n x: !importantish; }"
        val lexer = XcssLexer()
        lexer.start(text)
        val important = mutableListOf<String>()
        while (lexer.tokenType != null) {
            val restart = XcssLexer()
            restart.start(text, lexer.tokenStart, text.length, lexer.state)
            assertEquals(lexer.tokenType, restart.tokenType)
            assertEquals(lexer.tokenEnd, restart.tokenEnd)
            if (lexer.tokenType == XcssTokens.IMPORTANT) important.add(text.substring(lexer.tokenStart, lexer.tokenEnd))
            lexer.advance()
        }
        assertEquals(listOf("!important", "! IMPORTANT"), important)
        assertEquals(listOf(XcssColors.IMPORTANT), XcssSyntaxHighlighter().getTokenHighlights(XcssTokens.IMPORTANT).toList())
        assertTrue(XcssColorSettingsPage().attributeDescriptors.any { it.key == XcssColors.IMPORTANT })
    }
    fun testFileTypeAndFlatRecovery() {
        val file = myFixture.configureByText("test.xcss", ".a { @:paint(\ncolor: red; } .later { width: --size; }")
        assertEquals(XcssLanguage, file.language)
        assertEquals(XcssFileType.INSTANCE, file.fileType)
        assertEquals(file.text, file.node.text)
    }
    fun testLexerRestartsAtEveryToken() {
        val text = "/* 😀\n comment */ @vars { --size: length = 1px; } .café { content: \"hi\"; }"
        val lexer = XcssLexer()
        lexer.start(text)
        var count = 0
        while (lexer.tokenType != null) {
            val restarted = XcssLexer()
            restarted.start(text, lexer.tokenStart, text.length, lexer.state)
            assertEquals(lexer.tokenType, restarted.tokenType)
            assertEquals(lexer.tokenEnd, restarted.tokenEnd)
            assertTrue(lexer.tokenEnd > lexer.tokenStart)
            count++; lexer.advance()
        }
        assertTrue(count > 10)
    }
    fun testSemanticLegendAndLexicalFallback() {
        assertEquals(listOf("function", "parameter", "variable", "namespace", "type", "class", "enumMember", "property",
            "selectorId", "selectorTag", "selectorAttribute", "pseudoClass", "pseudoElement", "selectorUniversal",
            "selectorNesting", "selectorCombinator", "selectorNamespace", "cssFunction", "cssKeyword", "cssColor",
            "xcssClassMember", "xcssProvidedVariable", "xcssImport"), XcssColors.semantic.keys.toList())
        assertTrue(XcssSyntaxHighlighter().getTokenHighlights(XcssTokens.VARIABLE).isNotEmpty())
        assertTrue(XcssSyntaxHighlighter().getTokenHighlights(XcssTokens.PARAMETER).isNotEmpty())
        assertTrue(XcssSyntaxHighlighter().getTokenHighlights(XcssTokens.COMMENT).isNotEmpty())
    }
    fun testLineCommentsEndAtNewlineOrEof() {
        for (newline in listOf("\n", "\r\n", "\r")) {
            val text = "// top-level { /* \" 😀" + newline +
                ".button { color: red; // trailing comment" + newline +
                "width: 1px; } // end of file"
            val lexer = XcssLexer()
            lexer.start(text)
            val comments = mutableListOf<String>()
            val properties = mutableListOf<String>()
            while (lexer.tokenType != null) {
                val restarted = XcssLexer()
                restarted.start(text, lexer.tokenStart, text.length, lexer.state)
                assertEquals(lexer.tokenType, restarted.tokenType)
                assertEquals(lexer.tokenEnd, restarted.tokenEnd)
                val value = text.substring(lexer.tokenStart, lexer.tokenEnd)
                if (lexer.tokenType == XcssTokens.LINE_COMMENT) comments.add(value)
                if (lexer.tokenType == XcssTokens.PROPERTY) properties.add(value)
                assertTrue(lexer.tokenEnd > lexer.tokenStart)
                lexer.advance()
            }
            assertEquals(listOf("// top-level { /* \" 😀", "// trailing comment", "// end of file"), comments)
            assertEquals(listOf("color", "width"), properties)
        }
    }
    fun testCommentMarkersInsideStringsAndBlockComments() {
        val text = "\"https://example.com\" '// text' /* // block */ //"
        val lexer = XcssLexer()
        lexer.start(text)
        val tokens = mutableListOf<Pair<com.intellij.psi.tree.IElementType, String>>()
        while (lexer.tokenType != null) {
            if (lexer.tokenType != com.intellij.psi.TokenType.WHITE_SPACE) {
                tokens.add(lexer.tokenType!! to text.substring(lexer.tokenStart, lexer.tokenEnd))
            }
            lexer.advance()
        }
        assertEquals(listOf(
            XcssTokens.STRING to "\"https://example.com\"",
            XcssTokens.STRING to "'// text'",
            XcssTokens.COMMENT to "/* // block */",
            XcssTokens.LINE_COMMENT to "//",
        ), tokens)
    }
    fun testLineCommentHighlightingAndPsi() {
        val highlighter = XcssSyntaxHighlighter()
        assertEquals(listOf(com.intellij.openapi.editor.DefaultLanguageHighlighterColors.LINE_COMMENT),
            highlighter.getTokenHighlights(XcssTokens.LINE_COMMENT).toList())
        assertEquals(listOf(com.intellij.openapi.editor.DefaultLanguageHighlighterColors.BLOCK_COMMENT),
            highlighter.getTokenHighlights(XcssTokens.COMMENT).toList())
        val file = myFixture.configureByText("comments.xcss", "// comment\n.button { color: red; }")
        assertTrue(file.findElementAt(3) is com.intellij.psi.PsiComment)
        assertEquals("// comment", file.findElementAt(3)?.text)
    }
    fun testNativeColorPickerSupportIsEnabled() {
        assertTrue(com.intellij.openapi.editor.ElementColorProvider.EP_NAME.extensionList.any { it is XcssColorProvider })
        val descriptor = CrossBreezeDescriptor(project, java.nio.file.Path.of("."))
        assertEquals(com.intellij.platform.lsp.api.customization.LspDocumentColorDisabled, descriptor.lspCustomization.documentColorCustomizer)
    }
    fun testSignedNumbersAndRestart() {
        val text = "-25.5px -.5px +0.5% -2 1e-3px --size -webkit-name 10px - 2px"
        val lexer = XcssLexer()
        lexer.start(text)
        val numbers = mutableListOf<String>()
        while (lexer.tokenType != null) {
            val restart = XcssLexer()
            restart.start(text, lexer.tokenStart, text.length, lexer.state)
            assertEquals(lexer.tokenType, restart.tokenType)
            assertEquals(lexer.tokenEnd, restart.tokenEnd)
            val value = text.substring(lexer.tokenStart, lexer.tokenEnd)
            if (value == "-") assertEquals(XcssTokens.PUNCTUATION, lexer.tokenType)
            if (value == "--size") assertEquals(XcssTokens.VARIABLE, lexer.tokenType)
            if (value == "-webkit-name") assertEquals(XcssTokens.IDENTIFIER, lexer.tokenType)
            if (lexer.tokenType == XcssTokens.NUMBER) numbers.add(value)
            lexer.advance()
        }
        assertEquals(listOf("-25.5px", "-.5px", "+0.5%", "-2", "1e-3px", "10px", "2px"), numbers)
    }
    fun testAliasesValidation() {
        assertEquals(listOf("src/*"), CrossBreezeSettings.parseAliases("""{"@styles/*":["src/*"]}""")["@styles/*"])
    }
    fun testSemanticTokensUseStableRendererAndRetainColorMapping() {
        val file = myFixture.configureByText("selectors.xcss", ".button { color: red; }")
        val descriptor = CrossBreezeDescriptor(project, java.nio.file.Path.of("."))
        val support = descriptor.lspCustomization.semanticTokensCustomizer as com.intellij.platform.lsp.api.customization.LspSemanticTokensSupport
        assertFalse(support.shouldAskServerForSemanticTokens(file))
        for ((type, key) in XcssColors.semantic) {
            assertEquals(key, support.getTextAttributesKey(type, emptyList()))
        }
        assertEquals("XCSS.CLASS", XcssColors.CLASS.externalName)
        assertEquals(XcssColors.semantic.size + 1, XcssColorSettingsPage().attributeDescriptors.map { it.key }.toSet().size)
    }
}
