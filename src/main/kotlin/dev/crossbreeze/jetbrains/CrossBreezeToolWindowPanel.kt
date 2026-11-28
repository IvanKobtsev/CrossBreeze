package dev.crossbreeze.jetbrains

import com.intellij.openapi.Disposable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.AlphaComposite
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.RenderingHints
import java.nio.file.Path
import javax.swing.AbstractButton
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSeparator
import javax.swing.JToggleButton

internal class CrossBreezeToolWindowPanel(
    private val project: Project,
    private val pluginRoot: () -> Path,
    openSettings: () -> Unit = {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, CrossBreezeConfigurable::class.java)
    },
    reload: () -> Unit = { CrossBreezeRestartAction.restart(project) },
) : Disposable {
    val component = JPanel(BorderLayout())
    private val cards = JPanel(CardLayout())
    private var importPanel: CrossBreezeImportPanel? = null

    init {
        val group = ButtonGroup()
        fun tab(id: String, tooltip: String, icon: Icon? = null, text: String? = null) =
            ToolbarToggleButton(icon).apply {
                this.text = text
                configure(tooltip, text != null)
                group.add(this)
                isSelected = id == "config"
                addActionListener { showScreen(id) }
            }
        val toolbar = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(12)
            add(toolbarRow(
                tab("config", "Open XCSS config", icon("config")),
                tab("report", "Open XCSS check report", icon("report")),
                tab("crossfigma", "Open CrossFigma", text = "CrossFigma"),
            ), BorderLayout.WEST)
            add(toolbarRow(
                actionButton(icon("settings"), "Open CrossBreeze settings", openSettings),
                actionButton(icon("restart"), "Reload CrossBreeze", reload),
            ), BorderLayout.EAST)
        }
        component.add(JPanel(BorderLayout()).apply {
            add(toolbar, BorderLayout.CENTER)
            add(JSeparator(), BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        val config = XcssConfigPanel(project)
        Disposer.register(this, config)
        cards.add(config.component, "config")
        cards.add(placeholder("XCSS check report", "XCSS check report is not implemented yet."), "report")
        component.add(cards, BorderLayout.CENTER)
        showScreen("config")
    }

    private fun showScreen(id: String) {
        if (id == "crossfigma" && importPanel == null) {
            val panel = CrossBreezeImportPanel(project, pluginRoot)
            Disposer.register(this, panel)
            importPanel = panel
            cards.add(panel.component, id)
        }
        // Retain the import panel, including active cell editors and running operations.
        (cards.layout as CardLayout).show(cards, id)
    }

    override fun dispose() = Unit // Child import panel is disposed by Disposer.

    private fun icon(name: String) = IconLoader.getIcon("/icons/toolbar/$name.svg", javaClass)

    private fun placeholder(title: String, message: String): JComponent = JBScrollPane(
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            border = JBUI.Borders.empty(12)
            add(JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(JBLabel(title).apply { font = font.deriveFont(java.awt.Font.BOLD) })
                add(Box.createVerticalStrut(JBUI.scale(8)))
                add(JBLabel(message))
            }, BorderLayout.NORTH)
        }
    ).apply { border = JBUI.Borders.empty() }

    private fun toolbarRow(vararg controls: JComponent) = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
        isOpaque = false
        controls.forEachIndexed { index, control ->
            if (index > 0) add(Box.createHorizontalStrut(JBUI.scale(2)))
            add(control)
        }
    }

    private fun actionButton(icon: Icon, tooltip: String, action: () -> Unit) = ToolbarButton(icon).apply {
        configure(tooltip)
        addActionListener { action() }
    }

    private fun AbstractButton.configure(tooltip: String, textButton: Boolean = false) {
        val size = JBUI.size(26, 26)
        if (textButton) size.width = getFontMetrics(font).stringWidth(text) + JBUI.scale(16)
        preferredSize = size
        minimumSize = size
        maximumSize = size
        margin = Insets(0, 0, 0, 0)
        toolTipText = tooltip
        accessibleContext.accessibleName = tooltip
        isContentAreaFilled = false
        isFocusPainted = false
        isRolloverEnabled = true
        border = JBUI.Borders.empty()
    }
}

// Match LocaleBreeze's rounded toolbar hover and selection treatment.
private fun paintToolbarButton(button: AbstractButton, graphics: Graphics, paintContent: (Graphics) -> Unit) {
    val g = graphics.create() as Graphics2D
    try {
        if (!button.isEnabled) {
            g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.4f)
        } else if (button.model.isSelected || button.model.isRollover || button.model.isPressed) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = if (button.model.isSelected || button.model.isPressed) {
                JBColor.namedColor("ActionButton.pressedBackground", JBColor(Color(0xC9CCD1), Color(0x5A5D5F)))
            } else {
                JBColor.namedColor("ActionButton.hoverBackground", JBColor(Color(0xDFE1E5), Color(0x4C5052)))
            }
            g.fillRoundRect(0, 0, button.width, button.height, JBUI.scale(6), JBUI.scale(6))
        }
        paintContent(g)
    } finally {
        g.dispose()
    }
}

private class ToolbarButton(icon: Icon) : JButton(icon) {
    override fun paintComponent(graphics: Graphics) = paintToolbarButton(this, graphics) { super.paintComponent(it) }
}

private class ToolbarToggleButton(icon: Icon?) : JToggleButton(icon) {
    override fun paintComponent(graphics: Graphics) = paintToolbarButton(this, graphics) { super.paintComponent(it) }
}
