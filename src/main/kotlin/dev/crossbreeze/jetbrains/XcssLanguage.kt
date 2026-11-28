package dev.crossbreeze.jetbrains

import com.intellij.lang.Language
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.util.IconLoader

object XcssLanguage : Language("XCSS")
object XcssIcons {
    @JvmField val File: javax.swing.Icon = IconLoader.getIcon("/icons/xcss.svg", XcssIcons::class.java)
}

class XcssFileType private constructor() : LanguageFileType(XcssLanguage) {
    override fun getName() = "XCSS"
    override fun getDescription() = "XCSS stylesheet"
    override fun getDefaultExtension() = "xcss"
    override fun getIcon() = XcssIcons.File
    companion object { @JvmField val INSTANCE = XcssFileType() }
}
