package com.coach.desktop.books

import java.util.Locale
import kotlin.math.abs

/** Printed chapter openings have an isolated chapter label, then its title and prose. */
internal object PrintedChapterOpenings {
    private val marker = Regex("""(?i)^chap(?:ter|\.)\s*([ivxlcdm]+|\d{1,3})[.,:]?$""")
    private val contents = Regex("""(?i)^[\W\dilvxcm]*(?:table\s+of\s+)?contents(?:[.,:]|\s|$)[\W\d ilvxcm]*$""")
    private val pageReferences = Regex("""(?i)\bpp?\.\s*\d+|\.{3,}\s*\d+""")
    private val scanMarker = Regex("""(?i)^(book|chapter|chap\.)\s+([ivxlcdm1thy]{1,8}|\d{1,3})[.。,:、]?$""")
    private val contentsPageRange = Regex("""(?i)\s*,?\s+pp?\.\s*(\d{1,4})\s*[-–—]""")
    private val leadingPageNumber = Regex("""^(\d{1,4})\s+(.+)$""")
    private val trailingPageNumber = Regex("""^(.+?)\s+(\d{1,4})[.]?$""")
    private val roman = Regex("""M{0,3}(?:CM|CD|D?C{0,3})(?:XC|XL|L?X{0,3})(?:IX|IV|V?I{0,3})""")
    private val textLine = Regex("""(?m)^[\t ]*(\S[^\r\n]*)""")
    private val word = Regex("""[A-Za-z]{4,}""")
    private data class Opening(val page: Int, val title: String, val strict: Boolean, val chapterLike: Boolean, val y: Double?)
    private data class ScanLine(val text: String, val offset: Int)
    private data class ContentsChapter(val book: String, val number: String, val title: String, val printedPage: Int)

    fun isContents(lines: List<String>): Boolean =
        lines.take(4).any { contents.matches(it.trim()) } ||
            lines.count { marker.matches(it.trim()) } >= 2 && lines.count { pageReferences.containsMatchIn(it) } >= 2 ||
            lines.take(10).any { it.trim().equals("Page.", true) } &&
            lines.count { it.trimEnd().lastOrNull()?.isDigit() == true } >= 4

    fun detect(pages: List<BookPage>, typography: Map<Int, List<PageLineTypography>>): List<BookOutlineItem> {
        val displayWords by lazy {
            pages.asSequence().flatMap { word.findAll(it.text) }.map { it.value.lowercase(Locale.ROOT) }
                .groupingBy { it }.eachCount()
        }
        if (pages.count { it.ocr } * 2 > pages.size) {
            val scanned = scanOpenings(pages)
            if (scanned.isNotEmpty()) return scanned
        }
        val candidates = mutableListOf<Opening>()
        for (page in pages) {
            val rows = typography[page.number].orEmpty().filter { it.rowText.isNotBlank() }
            val lines = if (rows.isEmpty()) page.text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
                else rows.map { it.rowText.trim() }
            if (lines.size < 4 || isContents(lines)) continue
            for ((i, label) in lines.withIndex()) {
                val heading = lines.getOrNull(i + 1) ?: continue
                val cleanLabel = label.trimStart { it.isWhitespace() || it in "\u2018\u2019\u201c\u201d'" }
                val ordinal = marker.matchEntire(cleanLabel)?.groupValues?.get(1)
                val strict = ordinal != null && cleanLabel.first().isUpperCase() &&
                    (page.ocr || ordinal.first().isLetter())
                // Some scan text layers misread the large type. Recover only in the same opening
                // layout as legible labels elsewhere, with a second, distinct display-title row.
                val gapBefore = if (i > 0 && rows.isNotEmpty()) rows[i].yNorm - rows[i - 1].yNorm else 0.0
                val gapAfter = if (rows.isNotEmpty()) rows[i + 1].yNorm - rows[i].yNorm else 0.0
                val display = i in 1..4 && gapBefore >= 0.065 && gapAfter >= 0.025 &&
                    label.length in 3..23 && heading.length in 4..85 &&
                    heading.count(Char::isUpperCase) > heading.count(Char::isLowerCase)
                if (!strict && !display) continue
                // A running header may also consist of just the chapter label.
                if (i == 0 && rows.size > 1 && rows[1].yNorm - rows[0].yNorm < 0.035) continue
                val title = if (display) {
                    val titleRows = lines.drop(i + 1).take(3).takeWhile(::isDisplayTitle)
                    val title = titleRows.ifEmpty { listOf(heading) }.joinToString(" ")
                    cleanDisplayTitle(title) { displayWords }
                } else cleanLabel
                candidates += Opening(page.number, title, strict, label.startsWith("c", true), rows.getOrNull(i)?.yNorm)
                break
            }
        }
        val anchors = candidates.filter { it.strict }
        if (anchors.size < 2 || anchors.map { it.title.lowercase() }.distinct().size < 2) return emptyList()
        val layouts = anchors.mapNotNull { it.y }
        fun matchesLayout(opening: Opening): Boolean =
            opening.y != null && layouts.count { abs(it - opening.y) < 0.04 } >= 2
        val legible = candidates.filter { it.strict || it.chapterLike && matchesLayout(it) }
        val extent = legible.first().page..legible.last().page
        val accepted = candidates.filter { it.strict || it.page in extent && matchesLayout(it) }
        return accepted.map { BookOutlineItem(it.title, 1, it.page, HeadingSource.HEADING_RULE) }
    }

    private fun scanOpenings(pages: List<BookPage>): List<BookOutlineItem> {
        val parts = mutableListOf<BookOutlineItem>()
        val chapters = mutableListOf<BookOutlineItem>()
        val printedPartNumbers = mutableMapOf<String, String>()
        val printedChapters = mutableListOf<ContentsChapter>()
        var contentsBook: String? = null
        var lastChapter: String? = null
        for (page in pages) {
            if (!page.ocr) continue
            val lines = textLine.findAll(page.text).map {
                val line = it.groups[1]!!
                ScanLine(line.value.trimEnd(), line.range.first)
            }.toList()
            val contentsPage = isContents(lines.map { it.text })
            for ((index, line) in lines.withIndex()) {
                val marker = scanMarker.matchEntire(line.text) ?: continue
                val isPart = marker.groupValues[1].equals("book", true)
                val number = scanOrdinal(marker.groupValues[2]) ?: continue
                if (contentsPage && !isPart) {
                    val book = contentsBook ?: continue
                    val titleLine = lines.getOrNull(index + 1)?.text ?: continue
                    val reference = contentsPageRange.find(titleLine) ?: continue
                    if (chapters.isEmpty()) {
                        printedChapters += ContentsChapter(book, number, titleLine.substring(0, reference.range.first).trimEnd(','),
                            reference.groupValues[1].toInt())
                    }
                    continue
                }
                if (if (contentsPage) chapters.isNotEmpty() else isPart && index > 1) continue
                val title = lines.asSequence().drop(index + 1).take(3)
                    .takeWhile { isDisplayTitle(it.text) }.joinToString(" ") { it.text }
                if (title.isEmpty() || pageReferences.containsMatchIn(title)) continue
                val partKey = if (isPart) title.replace(Regex("""[^\p{L}]"""), "").lowercase(Locale.ROOT) else ""
                if (contentsPage) {
                    printedPartNumbers.putIfAbsent(partKey, number)
                    contentsBook = number
                } else if (isPart) {
                    val repeatsPrevious = parts.lastOrNull()?.title?.startsWith("Book $number. ") == true
                    val partNumber = if (repeatsPrevious) printedPartNumbers[partKey] ?: number else number
                    parts += BookOutlineItem("Book $partNumber. $title", 1, page.number, HeadingSource.HEADING_RULE, line.offset)
                    lastChapter = null
                } else if (number != lastChapter) {
                    chapters += BookOutlineItem("Chapter $number. $title", 2, page.number, HeadingSource.HEADING_RULE, line.offset)
                    lastChapter = number
                }
            }
        }
        if (chapters.size < 2) return emptyList()
        val acceptedParts = parts.filterIndexed { index, part ->
            val next = parts.getOrNull(index + 1)
            chapters.any { it.page >= part.page && (next == null || it.page < next.page) }
        }
        // A scan can omit the opening leaf. Use the printed contents only when two
        // consecutive running heads confirm the new chapter immediately after that leaf.
        acceptedParts.lastOrNull()?.let { lastPart ->
            val entry = printedChapters.lastOrNull { lastPart.title.startsWith("Book ${it.book}. ") }
            if (entry != null && chapters.none { it.page >= lastPart.page && it.title.startsWith("Chapter ${entry.number}. ") }) {
                recoverMissingOpening(pages, chapters.last().page, entry)?.let { chapters += it }
            }
        }
        val ordered = (acceptedParts + chapters).sortedWith(compareBy(BookOutlineItem::page, BookOutlineItem::startOffset))
        return if (acceptedParts.isNotEmpty()) ordered else ordered.map { it.copy(level = 1) }
    }

    private fun recoverMissingOpening(pages: List<BookPage>, after: Int, entry: ContentsChapter): BookOutlineItem? {
        val keys = word.findAll(entry.title).map { it.value.lowercase(Locale.ROOT) }.filter { it.length >= 7 }.toSet()
        if (keys.isEmpty()) return null
        fun printedHead(page: BookPage): Pair<Int, String>? {
            val head = page.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
            if (head.length > 120) return null
            leadingPageNumber.matchEntire(head)?.let { return it.groupValues[1].toInt() to it.groupValues[2] }
            trailingPageNumber.matchEntire(head)?.let { return it.groupValues[2].toInt() to it.groupValues[1] }
            return null
        }
        val candidate = pages.asSequence().filter { it.number > after && it.ocr }.windowed(3)
            .firstOrNull { (previous, page, next) ->
                val before = printedHead(previous)?.first ?: return@firstOrNull false
                val here = printedHead(page) ?: return@firstOrNull false
                val following = printedHead(next) ?: return@firstOrNull false
                val sharedWords = word.findAll(here.second.lowercase(Locale.ROOT)).map { it.value }.toSet()
                    .intersect(word.findAll(following.second.lowercase(Locale.ROOT)).map { it.value }.toSet())
                previous.number + 1 == page.number && page.number + 1 == next.number &&
                    before in entry.printedPage - 3 until entry.printedPage &&
                    here.first == entry.printedPage + 1 && following.first == entry.printedPage + 2 &&
                    keys.any { it in sharedWords }
            }?.get(1) ?: return null
        return BookOutlineItem("Chapter ${entry.number}. ${entry.title}", 2, candidate.number, HeadingSource.HEADING_RULE)
    }

    private fun scanOrdinal(raw: String): String? {
        if (raw.all(Char::isDigit)) return raw
        val upper = raw.uppercase(Locale.ROOT)
        if (roman.matches(upper)) return upper
        return upper.replace('L', 'I').replace('T', 'I').replace('1', 'I')
            .replace("H", "II").replace('Y', 'V').takeIf(roman::matches)
    }

    private fun isDisplayTitle(line: String): Boolean {
        val letters = line.count(Char::isLetter)
        return line.length in 4..90 && letters >= 4 &&
            line.count(Char::isUpperCase) * 3 >= letters * 2 &&
            !scanMarker.matches(line) && line.trimEnd().lastOrNull()?.isDigit() != true
    }

    private fun cleanDisplayTitle(title: String, words: () -> Map<String, Int>): String =
        word.replace(title) { match ->
            val raw = match.value
            val lower = raw.lowercase(Locale.ROOT)
            if (raw == lower || raw == raw.uppercase(Locale.ROOT)) return@replace raw
            // Only repair a rare token when there is one close spelling repeatedly printed in the book.
            val counts = words()
            val correction = if (raw.length < 5 || counts.getOrDefault(lower, 0) > 2) null else
                counts.asSequence().filter { (candidate, count) ->
                    count >= 4 && candidate.first() == lower.first() &&
                        (oneExtraLetter(candidate, lower) || oneExtraLetter(lower, candidate))
                }.map { it.key }.take(2).toList().singleOrNull()
            (correction ?: lower).uppercase(Locale.ROOT)
        }

    private fun oneExtraLetter(longer: String, shorter: String): Boolean {
        if (longer.length != shorter.length + 1) return false
        val firstMismatch = shorter.indices.firstOrNull { longer[it] != shorter[it] } ?: return true
        return longer.regionMatches(firstMismatch + 1, shorter, firstMismatch, shorter.length - firstMismatch)
    }
}
