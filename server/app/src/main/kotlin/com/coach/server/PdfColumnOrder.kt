package com.coach.server

import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * PDFBox's position sort reads a two-column page row by row, so the right column's lines are
 * mixed into the left column's. When a continuous empty gutter has several prose lines on both
 * sides, read the left column through before the right one; a line that crosses the gutter
 * (title, abstract, wide figure caption) ends the band. Pages without that evidence stay unchanged.
 */
internal class ColumnOrderStripper : PDFTextStripper() {
    override fun writePage() {
        val page = document.getPage(currentPageNo - 1)
        val article = charactersByArticle.singleOrNull()
        if (page.rotation == 0 && article != null) {
            val groups = columnGroups(article, page.cropBox.width)
            if (groups.isNotEmpty()) {
                charactersByArticle.clear()
                charactersByArticle.addAll(groups)
                val savedEnd = articleEnd
                articleEnd = "\n"
                try {
                    super.writePage()
                } finally {
                    articleEnd = savedEnd
                    charactersByArticle.clear()
                    charactersByArticle.add(article)
                }
                return
            }
        }
        super.writePage()
    }
}

internal fun columnGroups(positions: List<TextPosition>, width: Float): List<MutableList<TextPosition>> {
    if (positions.size < 160 || width <= 0f || positions.any { it.dir != 0f }) return emptyList()
    val clearance = width * 0.006f
    val rows = mutableListOf<MutableList<TextPosition>>()
    for (glyph in positions.sortedBy { it.yDirAdj }) {
        val row = rows.lastOrNull()
        if (row == null || abs(glyph.yDirAdj - row.first().yDirAdj) > 1.5f) rows.add(mutableListOf(glyph))
        else row.add(glyph)
    }
    val centered = splitBands(rows, width / 2, clearance)
    if (centered.isNotEmpty()) return centered

    val bins = 500
    val occupied = BooleanArray(bins + 1)
    for (glyph in positions) {
        val first = ((glyph.xDirAdj - clearance) * bins / width).roundToInt().coerceIn(0, bins)
        val last = ((glyph.xDirAdj + glyph.widthDirAdj + clearance) * bins / width).roundToInt().coerceIn(0, bins)
        for (i in first..last) occupied[i] = true
    }
    val cut = (bins / 5..bins * 4 / 5).filter { !occupied[it] }.minByOrNull { abs(it - bins / 2) } ?: return emptyList()
    return splitBands(rows, width * cut / bins, clearance, continuousGutter = true)
}

private fun splitBands(
    rows: List<List<TextPosition>>, cut: Float, clearance: Float, continuousGutter: Boolean = false,
): List<MutableList<TextPosition>> {
    val groups = mutableListOf<MutableList<TextPosition>>()
    val band = mutableListOf<List<TextPosition>>()
    var ordinary = mutableListOf<TextPosition>()
    var split = false
    fun flushBand() {
        val left = mutableListOf<TextPosition>()
        val right = mutableListOf<TextPosition>()
        val leftLines = mutableListOf<Float>()
        val rightLines = mutableListOf<Float>()
        for (row in band) {
            val (a, b) = row.partition { it.xDirAdj < cut }
            left.addAll(a)
            right.addAll(b)
            if (a.count { it.unicode.orEmpty().any(Char::isLetter) } >= 16) leftLines.add(row.first().yDirAdj)
            if (b.count { it.unicode.orEmpty().any(Char::isLetter) } >= 16) rightLines.add(row.first().yDirAdj)
        }
        val minOverlap = if (continuousGutter) 16f else 20f
        if (leftLines.size >= 3 && rightLines.size >= 3 &&
            minOf(leftLines.last(), rightLines.last()) - maxOf(leftLines.first(), rightLines.first()) >= minOverlap) {
            if (ordinary.isNotEmpty()) groups.add(ordinary)
            groups.add(left)
            groups.add(right)
            ordinary = mutableListOf()
            split = true
        } else band.forEach(ordinary::addAll)
        band.clear()
    }
    for (row in rows) {
        if (row.any { it.xDirAdj < cut + clearance && it.xDirAdj + it.widthDirAdj > cut - clearance }) {
            if (band.isNotEmpty()) flushBand()
            ordinary.addAll(row)
        } else band.add(row)
    }
    flushBand()
    if (!split) return emptyList()
    if (ordinary.isNotEmpty()) groups.add(ordinary)
    return groups
}
