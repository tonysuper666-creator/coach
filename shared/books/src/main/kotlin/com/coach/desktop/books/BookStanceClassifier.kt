package com.coach.desktop.books

import com.coach.protocol.BookStance
import com.coach.protocol.BookStanceGuard

internal object BookStanceClassifier {
    private val hexagram = Regex("卦辭|卦辞|爻辭|爻辞|六爻|彖曰|象曰|初[九六]|[九六][二三四五]|上[九六]")
    private val occult = Regex("""(?i)\b(?:hermetic|theosoph(?:y|ical)|occultism|astrology|astral|alchemy|divination|tarot)\b|占筮|占卜|塔罗|塔羅""")
    private val classical = Regex("""(?i)\b(?:socrates|plato|stoics?|common[\s-]?wealth|principality|principalities)\b|子曰|孔子|道德經|道德经|莊子|曰：""")
    private val journal = Regex("""(?i)\b(?:memoirs?|autobiography|diary|journals?|letters to)\b|自传|自傳|日记|日記|书信|書信""")
    private val correspondence = Regex("""(?im)^\s*(?:dear\s+\p{L}+(?:\s+\p{L}+){0,3}[,:]|yours (?:truly|sincerely|faithfully)|敬启者|敬啟者|此致敬礼|此致敬禮)""")
    private val commentary = Regex("""疏曰|注曰|註曰|[王鄭郑孔][\p{IsHan}]{1,2}[注註]|經文|经文""")
    private val chineseSpeech = Regex("""[说道問问答喊]道?[：，]?[「“]|[」”][，。]?(?:他|她|那人)""")
    private val firstPerson = Regex("""(?i)\b(?:I|my|myself)\b|我曾|我在""")
    private val science = Regex("""(?i)\b(?:species|natural selection|economics|economy|sociology|physics|biology|statistics|psychology|english law|wealth of nations|openstax)\b|天演|物競|物竞|自然選擇|自然选择""")
    private val doi = Regex("""(?i)\b10\.\d{4,9}/\S+""")
    private val publication = Regex("""(?i)\b(?:published|accepted|keywords|original research)\b""")
    private val argument = Regex("""(?i)\b(?:liberty|political philosophy|treatise|inquiry into)\b""")

    fun classify(book: Textbook, signals: ReadingMethodSignals, sample: String): BookStanceResolution.Determined {
        val title = book.title.replace(Regex("[-_]+"), " ")
        val evidence = title + "\n" + sample
        val genre = signals.genre
        fun result(stance: BookStance, reason: String, second: BookStance? = null, guard: BookStanceGuard? = null) =
            BookStanceResolution.Determined(stance, second, setOfNotNull(guard), "auto", reason)

        val hexagramCues = hexagram.findAll(evidence).map { it.value }.distinct().take(3).toList()
        if (hexagramCues.size >= 2) {
            return result(BookStance.ESOTERIC, "经文中有" + hexagramCues.joinToString("、") { "「$it」" } + "等卦爻用语。", BookStance.CLASSIC, BookStanceGuard.ESOTERIC)
        }
        val occultCue = occult.find(title) ?: occult.find(sample)?.takeIf { occult.findAll(sample).take(4).count() == 4 }
        if (occultCue != null) return result(BookStance.ESOTERIC, "书中以「${occultCue.value}」解释本书的体系。", guard = BookStanceGuard.ESOTERIC)
        if (Regex("""(?i)\bmeditations\b|沉思录|沉思錄""").containsMatchIn(evidence.take(5000)) &&
            Regex("(?i)aurelius|antoninus|stoic|安东尼|奧理略").containsMatchIn(evidence)) {
            return result(BookStance.LIFE, "卷首列出马可·奥勒留的沉思，以自省谈处世。", BookStance.CLASSIC)
        }
        if (signals.classicalChinese || genre?.kind == ReadingGenreKind.SAYINGS || commentary.findAll(sample).take(3).count() == 3 || Regex("天演論|天演论|莊子|庄子").containsMatchIn(evidence)) {
            val second = if (Regex("天演|物競|物竞").containsMatchIn(evidence)) BookStance.KNOWLEDGE else null
            return result(BookStance.CLASSIC, if (second != null) "正文用古文和按语讨论演化。" else "全书有 ${signals.chapterCount} 个章篇节点，取样中有典籍章句或注文。", second)
        }
        if (genre?.kind == ReadingGenreKind.PAPER && (book.format == "pdf" || book.literatureMeta != null)) return result(BookStance.KNOWLEDGE, genre.reason)
        val front = sample.take(5000)
        if (book.format == "pdf" && doi.containsMatchIn(front) && publication.containsMatchIn(front)) {
            return result(BookStance.KNOWLEDGE, "首页有论文 DOI 和发表信息。")
        }
        val lifeCue = journal.find(title)
        if (lifeCue != null) return result(BookStance.LIFE, "卷首或书名以「${lifeCue.value}」说明写作形式。")
        if (correspondence.findAll(sample).take(3).count() == 3) return result(BookStance.LIFE, "正文多次出现书信的称呼或落款。")
        if (genre?.kind in setOf(ReadingGenreKind.ESSAY, ReadingGenreKind.DIALOGUE)) return result(BookStance.LIFE, requireNotNull(genre).reason)
        val namedSubject = science.find(title)
        if (namedSubject != null) return result(BookStance.KNOWLEDGE, "书名标出「${namedSubject.value}」这一研究主题。")
        if (signals.exerciseSections == 0 && chineseSpeech.findAll(sample).take(5).count() == 5) {
            return result(BookStance.ORIGINAL, "取样中多次出现人物直接对话，未见章末练习。", guard = BookStanceGuard.FICTION)
        }
        val philosophy = classical.findAll(evidence).take(6).toList()
        if (philosophy.size == 6 && Regex("""(?i)\b(?:justice|virtue|soul|sovereign|philosophy)\b""").containsMatchIn(sample)) {
            return result(BookStance.CLASSIC, "正文多次提到「${philosophy.first().value}」，并讨论德性或政体。")
        }
        if (genre?.kind == ReadingGenreKind.FICTION) return result(BookStance.ORIGINAL, genre.reason, guard = BookStanceGuard.FICTION)
        val classicCue = classical.find(evidence)
        if (classicCue != null) return result(BookStance.CLASSIC, "正文围绕「${classicCue.value}」展开思想讨论。")
        val firstCount = firstPerson.findAll(sample).count()
        if (firstCount >= 8 && firstCount * 400 >= sample.length) return result(BookStance.LIFE, "取样段落中有 $firstCount 处第一人称自述。")
        val subject = science.find(sample)
        if (subject != null && science.findAll(sample).take(5).count() == 5) return result(BookStance.KNOWLEDGE, "正文反复讨论「${subject.value}」等专业概念。")
        if (signals.exerciseSections > 0 || signals.formulaMarks >= 4 || argument.containsMatchIn(title)) {
            return result(BookStance.KNOWLEDGE, when {
                signals.exerciseSections > 0 -> "目录和正文有 ${signals.exerciseSections} 处练习。"
                signals.formulaMarks >= 4 -> "正文中有多处公式或数学关系。"
                else -> "书名表明本书围绕一个论题展开论述。"
            })
        }
        return result(BookStance.ORIGINAL, "目录和正文还没有足够线索，先按原文回答。")
    }
}
