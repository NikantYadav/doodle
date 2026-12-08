package dev.frizz.tablet.ui.screens

import dev.frizz.tablet.net.PanelSection
import dev.frizz.tablet.net.SectionKind
import dev.frizz.tablet.net.SectionWidth

/** Pure layout rules of the answer elements (unit tested). */
object PanelLayout {
    /** Narrower than this the elements are one column. Two halves need two readable cards. */
    const val PAIR_MIN_DP = 640

    /** The tablet's choice when the hub gave no `width`: wide things are full, small compact things are halves. */
    fun defaultWidth(s: PanelSection): SectionWidth = when (s.kind) {
        SectionKind.HERO, SectionKind.TILES, SectionKind.COMPARE, SectionKind.TABLE, SectionKind.TIMELINE,
        SectionKind.STEPS, SectionKind.IMAGE, SectionKind.TEXT -> SectionWidth.FULL
        SectionKind.STATS -> if (s.items.size <= 2) SectionWidth.HALF else SectionWidth.FULL
        SectionKind.PROGRESS, SectionKind.BARS, SectionKind.CHECKLIST, SectionKind.LIST, SectionKind.ACTIONS ->
            if (s.items.size <= 6) SectionWidth.HALF else SectionWidth.FULL
    }

    fun widthOf(s: PanelSection): SectionWidth = s.width ?: defaultWidth(s)

    /** Reading order kept; two consecutive halves share a row when [canPair], a lone half is a full row. */
    fun rows(sections: List<PanelSection>, canPair: Boolean): List<List<PanelSection>> {
        val out = mutableListOf<List<PanelSection>>()
        var i = 0
        while (i < sections.size) {
            val s = sections[i]
            val next = sections.getOrNull(i + 1)
            if (canPair && next != null && widthOf(s) == SectionWidth.HALF && widthOf(next) == SectionWidth.HALF) { out += listOf(s, next); i += 2 }
            else { out += listOf(s); i++ }
        }
        return out
    }
}
