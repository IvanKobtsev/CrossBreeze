package dev.crossbreeze.jetbrains

import com.intellij.openapi.components.service
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Exercise production service registration without the fake used by matching tests. */
class XcssCompletionServiceTest : BasePlatformTestCase() {
    private val descriptor = LightProjectDescriptor()
    override fun getProjectDescriptor() = descriptor

    fun testCallableCompletionCreatesRealService() {
        val settings = project.service<CrossBreezeSettings>()
        settings.state.enabled = false
        myFixture.configureByText("completion.xcss", ".a { @:<caret> }")
        settings.state.enabled = true
        try {
            // With no running server this returns no candidates, but it must still
            // instantiate the real project service through the completion contributor.
            myFixture.completeBasic()
            val source = project.service<XcssCallableCompletionSource>()
            assertInstanceOf(source, XcssLspCallableCompletionSource::class.java)
            assertSame(source, project.service<XcssCallableCompletionSource>())
        } finally {
            settings.state.enabled = false
        }
    }
}
