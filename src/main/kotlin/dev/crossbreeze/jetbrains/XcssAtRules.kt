package dev.crossbreeze.jetbrains

/**
 * Local name catalog: CSS at-rules (including nested rules), legacy aliases, and XCSS.
 * CSS source: https://drafts.csswg.org/indexes/#at-rules (2026-11-27).
 * Deprecated @document / viewport and vendor aliases are retained for existing stylesheets.
 */
internal object XcssAtRules {
    val names = ("""
        charset container counter-style custom-media custom-selector document font-face font-feature-values
        font-palette-values import keyframes layer media namespace page position-try property scope
        starting-style supports view-transition color-profile function mixin apply
        navigation when else contents location private supports-condition
        annotation character-variant historical-forms ornaments styleset stylistic swash
        top-left-corner top-left top-center top-right top-right-corner
        bottom-left-corner bottom-left bottom-center bottom-right bottom-right-corner
        left-top left-middle left-bottom right-top right-middle right-bottom
        -webkit-keyframes -moz-keyframes -o-keyframes -moz-document -ms-viewport -o-viewport viewport
        vars provided variants injection function util content raw
    """.trimIndent().split(Regex("\\s+"))).distinct().sorted()
}
