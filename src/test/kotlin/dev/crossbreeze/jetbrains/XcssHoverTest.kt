package dev.crossbreeze.jetbrains

import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.openapi.util.IconLoader
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.IconManager

class XcssHoverTest : BasePlatformTestCase() {
    fun testSourceFooterPreservesNativeFileIconAndPlainPathText() {
        val icon = XcssFileType.INSTANCE.icon
        val loader = IconManager.getInstance().getClassLoaderByClassName(XcssIcons::class.java.name)
        assertNotNull(loader)
        assertSame(icon, IconLoader.findIcon("dev.crossbreeze.jetbrains.XcssIcons.File", loader!!))

        val markdown = """
            ---

            <p><icon src="dev.crossbreeze.jetbrains.XcssIcons.File"/> &nbsp;src/styles/theme_[dark]&amp;light.xcss</p>
        """.trimIndent()
        val html = DocMarkdownToHtmlConverter.convert(project, markdown, XcssLanguage)
        assertTrue(html, html.contains("<icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\""))
        assertTrue(html, html.contains("src/styles/theme_[dark]&amp;light.xcss"))
        assertFalse(html, html.contains("<code"))
        assertFalse(html, html.contains("<em"))
    }
}
