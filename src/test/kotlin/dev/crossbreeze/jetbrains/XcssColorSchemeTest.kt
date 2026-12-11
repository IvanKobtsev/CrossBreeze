package dev.crossbreeze.jetbrains

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.impl.EditorColorsSchemeImpl
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.JDOMUtil
import com.intellij.psi.css.impl.util.CssHighlighter
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Color
import java.awt.Font

class XcssColorSchemeTest : BasePlatformTestCase() {
    fun testWorkingIdePaletteIsLoadedAsDarkDefaults() {
        val expected = mapOf(
            XcssColors.CLASS to (0x6F94FF to Font.PLAIN),
            XcssColors.CSS_COLOR to (0xFF8383 to Font.ITALIC),
            XcssColors.CSS_FUNCTION to (0xA793FF to Font.PLAIN),
            XcssColors.CSS_KEYWORD to (0x76B86A to Font.PLAIN),
            XcssColors.NAMESPACE to (0xFF8686 to Font.BOLD),
            XcssColors.PARAMETER to (0x9DD4E1 to (Font.BOLD or Font.ITALIC)),
            XcssColors.PROPERTY to (0x6CC7FF to Font.PLAIN),
            XcssColors.PSEUDO_CLASS to (0x779BFF to Font.PLAIN),
            XcssColors.SELECTOR_ATTRIBUTE to (0xC5ACC5 to Font.PLAIN),
            XcssColors.SELECTOR_TAG to (0xCFCD6D to Font.PLAIN),
            XcssColors.TS_CLASS_MEMBER to (0x6F94FF to Font.PLAIN),
            XcssColors.TYPE to (0x6F94FF to Font.PLAIN),
            XcssColors.VARIABLE to (0x71E8FF to Font.PLAIN),
        )
        val manager = EditorColorsManager.getInstance()
        val darcula = requireNotNull(manager.getScheme("Darcula"))
        val schemes = listOf(darcula) + listOf("Dark", "Islands Dark", "Darcula Contrast").mapNotNull(manager::getScheme)
        for (scheme in schemes) {
            for ((key, style) in expected) {
                val attributes = requireNotNull(scheme.getAttributes(key))
                assertEquals("${scheme.name}: ${key.externalName}", Color(style.first), attributes.foregroundColor)
                assertEquals("${scheme.name}: ${key.externalName} font", style.second, attributes.fontType)
            }
        }
    }

    fun testCustomSchemeInheritsDefaultsAndKeepsItsOwnOverrides() {
        val parent = requireNotNull(EditorColorsManager.getInstance().getScheme("Darcula"))
        val custom = EditorColorsSchemeImpl(parent)
        val override = TextAttributes(Color(0x12AB34), null, null, null, Font.ITALIC)
        custom.setAttributes(XcssColors.CLASS, override)
        assertEquals(override, custom.getAttributes(XcssColors.CLASS))
        assertEquals(Color(0x6F94FF), custom.getAttributes(XcssColors.TS_CLASS_MEMBER).foregroundColor)
        assertEquals(Color(0x9DD4E1), custom.getAttributes(XcssColors.PARAMETER).foregroundColor)
        assertEquals(Font.BOLD or Font.ITALIC, custom.getAttributes(XcssColors.PARAMETER).fontType)
    }

    fun testLightSchemeKeepsThemeAwareFallbacks() {
        val light = requireNotNull(EditorColorsManager.getInstance().getScheme("Default"))
        assertEquals(light.getAttributes(CssHighlighter.CSS_CLASS_NAME), light.getAttributes(XcssColors.CLASS))
        assertEquals(light.getAttributes(CssHighlighter.CSS_CLASS_NAME), light.getAttributes(XcssColors.TS_CLASS_MEMBER))
    }

    fun testBundledPaletteContainsOnlyXcssAttributes() {
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream("colorSchemes/XcssDark.xml"))
        val root = stream.use { JDOMUtil.load(it) }
        assertEquals(listOf("attributes"), root.children.map { it.name })
        val knownKeys = XcssColorSettingsPage().attributeDescriptors.map { it.key.externalName }.toSet()
        assertTrue(root.getChild("attributes").getChildren("option").all { it.getAttributeValue("name") in knownKeys })
    }
}
