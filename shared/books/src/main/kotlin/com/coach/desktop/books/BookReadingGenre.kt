package com.coach.desktop.books

internal enum class ReadingGenreKind { PAPER, SAYINGS, DIALOGUE, ESSAY, FICTION, CLASSICAL_PHILOSOPHY }

/** Evidence both recommendation screens can read from an imported book, including offline. */
internal data class BookReadingGenre(
    val kind: ReadingGenreKind,
    val reason: String,
    val detail: ExplainDetailLevel,
    val studyMode: BookStudyMode = BookStudyMode.READ_THROUGH,
) {
    companion object {
        const val SAMPLE_CHARS = 3000
        const val OPENING_PAGES = 8

        // Long novels and classics often open with a publisher's notice or a translator's introduction.
        fun bodyPages(pageCount: Int): List<Int> =
            (1..12).map { 1 + (pageCount - 1) * it / 13 }.distinct().filter { it > OPENING_PAGES }

        private val abstractHeading = Regex("""(?m)^\h*(?:Abstract|ABSTRACT|摘\h*要)(?:\h*$|[\h:：.—–-]+\S)""")
        private val structuredPaperMeta = Regex(
            """(?i)\b(?:10\.\d{4,9}/[-._;()/:A-Za-z0-9]+|doi\s*[:：]\s*10\.|arxiv\s*[:：]\s*\d{4}\.\d{4,5}|open\s+access\b|keywords\s*[:：]|PLOS\s+ONE\b|Frontiers\s+in\b)""",
        )
        private val research = Regex(
            """(?i)\b(?:this (?:paper|study|work|article)|we (?:propose|present|introduce|evaluate|investigate|examine|analyze)|arxiv|keywords|proceedings|introduction|methodology|methods|results|et\s+al\.)\b|关键词|本文""",
        )
        private val paperSectionHeading = listOf(
            Regex("""(?im)^\h*(?:\d+(?:\.\d+)*\.?\h+|[IVX]+\.\h+)?introduction\h*$"""),
            Regex("""(?im)^\h*(?:\d+(?:\.\d+)*\.?\h+|[IVX]+\.\h+)?(?:materials?\s+and\s+)?method(?:s|ology)\h*$"""),
            Regex("""(?im)^\h*(?:\d+(?:\.\d+)*\.?\h+|[IVX]+\.\h+)?(?:experiments?|evaluation)\h*$"""),
            Regex("""(?im)^\h*(?:\d+(?:\.\d+)*\.?\h+|[IVX]+\.\h+)?results?(?:\s+and\s+(?:analysis|discussion))?\h*$"""),
            Regex("""(?im)^\h*(?:\d+(?:\.\d+)*\.?\h+|[IVX]+\.\h+)?discussion(?:\s+and\s+conclusions?)?\h*$"""),
            Regex("""(?im)^\h*(?:\d+(?:\.\d+)*\.?\h+|[IVX]+\.\h+)?conclusions?\h*$"""),
            Regex("""(?im)^\h*(?:\d+(?:\.\d+)*\.?\h+|[IVX]+\.\h+)?references\h*$"""),
        )
        private val bookChapterToc = Regex(
            """(?i)^(?:(?:the\s+)?(?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|eleventh|twelfth)\s+(?:book|chapter)|(?:chapter|book|part)\s+(?:[0-9]{1,3}|[ivxlcdm]{1,7}))\b""",
        )
        private val numberedBookDivision = Regex(
            """(?i)^(?:book\s+(?:[ivxlcdm]{1,6}|\d{1,3})\b|(?:the\s+)?(?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|eleventh|twelfth)\s+book\b)""",
        )
        private val meditationsTitle = Regex("""(?i)^\s*meditations\b|沉思录|沉思錄""")
        private val stoicAphorism = Regex("""(?i)\b(?:marcus\s+aurelius|antoninus|epictetus|enchiridion)\b""")
        private val essayTitle = Regex("""(?i)\bessays?\b|散文|随笔|隨筆""")
        private val dialogueTitle = Regex("""(?i)\bdialog(?:ue)?s\b|对话录|對話錄""")
        private val socraticSpeaker = Regex("""\bSocrates\b""")
        private val socraticPartner = Regex("""\b(?:Glaucon|Adeimantus|Thrasymachus|Phaedo|Crito|Meno|Protagoras|Gorgias| Cebes)\b""")
        private fun isClassicTreatise(name: String, opening: String): Boolean {
            val lowerName = name.lowercase()
            val lowerOpen = opening.lowercase()
            return ("leviathan" in lowerName && ("common-wealth" in lowerOpen || "commonwealth" in lowerOpen || "hobbes" in lowerOpen)) ||
                (Regex("""\bthe\s+prince\b""").containsMatchIn(lowerName) && ("principalities" in lowerOpen || "machiavelli" in lowerOpen)) ||
                (Regex("""\bon\s+liberty\b""").containsMatchIn(lowerName) && ("liberty of thought" in lowerOpen || "john stuart mill" in lowerOpen))
        }
        private val fictionTitle = Regex("""(?i)\b(?:novel|fiction|stories)\b|小说|小說""")
        private val nonfictionTitle = Regex(
            """(?i)\b(?:autobiograph\w*|memoirs?|philosoph\w*|ethics|theosoph\w*|theolog\w*|history|treatise|principles|textbook|lectures?|slides?)\b|自传|自傳|哲学|哲學|历史|歷史|教材|讲义|講義""",
        )
        private val speech = Regex(
            """\b(?:said|says|replied|cried|answered|whispered|exclaimed)\s+(?:he|she|I|the \w+|[A-Z]\w+)\b|\b(?:[Hh]e|[Ss]he|I)\s+(?:said|replied|cried|answered)\b""",
        )
        private val detective = Regex("""(?i)\b(?:detective|clues?)\b""")
        private val whaling = Regex("""(?i)\b(?:whaling|whales?)\b""")
        private val sayings = Regex("""(?:子|孔子|子貢|子贡|子路|顏淵|颜渊)曰""")
        private val chronicleToc = Regex("""本紀|本纪|世家|列傳|列传""")

        fun detect(
            title: String,
            opening: String,
            body: String,
            materialKind: String?,
            tocTitles: List<String> = emptyList(),
            format: String = "",
            pageCount: Int = 0,
        ): BookReadingGenre? {
            val name = title.replace(Regex("""[-_]+"""), " ")
            val book = title.takeIf { it.isNotBlank() }?.let { "《$it》" }.orEmpty()
            val sample = "$opening\n$body"
            fun classicOrLiterary(kind: ReadingGenreKind, advice: String) = BookReadingGenre(
                kind = kind,
                reason = book + advice,
                detail = ExplainDetailLevel.ORIGINAL_ONLY,
                studyMode = BookStudyMode.READ_THROUGH,
            )

            if (isResearchPaper(opening, sample, materialKind, tocTitles, format, pageCount)) {
                val front = opening.take(SAMPLE_CHARS).lowercase().replace(Regex("""\s+"""), " ")
                val titleAndFront = (name.lowercase() + " " + front.substringBefore("abstract")).trim()
                val probe = "$titleAndFront $front"
                val focus = when {
                    "field study" in titleAndFront -> "对照实地研究的样本和结果，看结论适用于哪些情形。"
                    "student modeling" in titleAndFront -> "先弄清学生模型如何建立，再看模拟结果能支持哪些结论。"
                    "difficulty" in titleAndFront -> "先看研究怎样定义难度，再对照评价指标读结果。"
                    "bloom" in titleAndFront && "teachers" in titleAndFront -> "先看教师怎样用认知层级设计测验，再读研究如何评价这些题。"
                    "bloom" in titleAndFront -> "读方法时记下认知层级如何划分，再对照各层的评价结果。"
                    "useful" in titleAndFront && "questions" in titleAndFront -> "先弄清题目的有用性由谁评、怎样评，再读评价结果。"
                    ("simulation study" in probe || "wrench feasible set" in probe) && "constraints" in probe ->
                        "先看模型假设与约束公式怎样建立，再对照仿真结果读结论。"
                    ("search behaviour" in probe || "search behavior" in probe || "search queries" in probe) && "performance" in probe ->
                        "先看数据规模与指标定义，再分别对照检索行为与系统表现的结论。"
                    "determinants" in titleAndFront && ("vaccine" in titleAndFront || "survey" in probe || "cross-sectional" in probe) ->
                        "先看调查对象与问卷指标，再对照统计结果看哪些因素真正显著。"
                    else -> "先从摘要找出研究问题，再看作者用了什么证据、得出了什么结论。"
                }
                return BookReadingGenre(
                    kind = ReadingGenreKind.PAPER,
                    reason = book + "是一篇论文。" + focus,
                    detail = ExplainDetailLevel.BRIEF,
                    studyMode = BookStudyMode.QUESTION_DRIVEN,
                )
            }

            val hasChronicleToc = tocTitles.any { chronicleToc.containsMatchIn(it) }
            if (!hasChronicleToc && sayings.findAll(opening).take(5).count() == 5) {
                return classicOrLiterary(ReadingGenreKind.SAYINGS, "是语录体古籍。每读一则，先辨明谁在说、回应谁，再用自己的话解释这句话。")
            }
            if ((meditationsTitle.containsMatchIn(name) && (stoicAphorism.containsMatchIn(sample) || tocTitles.any { numberedBookDivision.containsMatchIn(it.trim()) })) ||
                Regex("""(?i)\benchiridion\b""").containsMatchIn(name)
            ) {
                val bookDivisions = tocTitles.count { numberedBookDivision.containsMatchIn(it.trim()) }
                val volumeClause = if (bookDivisions >= 2) "全书分 $bookDivisions 卷收录自省格言" else "分卷收录自省格言"
                return classicOrLiterary(ReadingGenreKind.CLASSICAL_PHILOSOPHY, "是古典哲学札记，$volumeClause。每读一则先停下来，体会作者在处境中的省察，再用自己的话说出要义。")
            }
            if (dialogueTitle.containsMatchIn(name)) {
                return classicOrLiterary(ReadingGenreKind.DIALOGUE, "以对话展开思辨。读一段，先说出谈论的问题，再看作者怎样回应。")
            }
            if (socraticSpeaker.findAll(sample).take(3).count() == 3 && socraticPartner.containsMatchIn(sample)) {
                return classicOrLiterary(ReadingGenreKind.CLASSICAL_PHILOSOPHY, "是古典哲学对话。每读完一轮问答，先理清争论的问题，再看论证怎样一步步推进。")
            }
            if (isClassicTreatise(name, opening)) {
                return classicOrLiterary(ReadingGenreKind.CLASSICAL_PHILOSOPHY, "是古典哲学论著。每读一章先抓住核心命题，再顺着作者的界定与推论读下去。")
            }
            if (essayTitle.containsMatchIn(name)) {
                return classicOrLiterary(ReadingGenreKind.ESSAY, "是散文随笔。读完一篇，挑出作者用的一个例子，说说它怎样引出这一篇的想法。")
            }
            val explicitFiction = fictionTitle.containsMatchIn(name) && !fictionTitle.matches(name.trim())
            val dialogueSceneFiction = !nonfictionTitle.containsMatchIn(name) &&
                speech.findAll(sample).take(6).count() == 6 &&
                sample.any { it in "“”\"" }
            if (explicitFiction || dialogueSceneFiction) {
                val advice = when {
                    detective.containsMatchIn(sample) ->
                        "读到线索时先猜它说明了什么，揭晓后再回看人物的推理。"
                    whaling.containsMatchIn(sample) ->
                        "沿航程读下去，把捕鲸见闻和人物的行动联系起来。"
                    else -> "读完一个场景，回想谁对谁说了什么，人物关系又怎样变了。"
                }
                return classicOrLiterary(ReadingGenreKind.FICTION, "是小说。" + advice)
            }
            return null
        }

        private fun isResearchPaper(
            opening: String,
            sample: String,
            materialKind: String?,
            tocTitles: List<String>,
            format: String,
            pageCount: Int,
        ): Boolean {
            if (materialKind.equals("PAPER", ignoreCase = true)) return true
            if (materialKind.equals("TEXTBOOK", ignoreCase = true) ||
                materialKind.equals("MONOGRAPH", ignoreCase = true) ||
                materialKind.equals("LECTURE_SLIDES", ignoreCase = true)
            ) {
                return false
            }
            if (pageCount > 80) return false
            if (format.equals("epub", ignoreCase = true)) return false
            if (tocTitles.count { bookChapterToc.containsMatchIn(it.trim()) } >= 2) return false

            if (abstractHeading.containsMatchIn(opening) && research.containsMatchIn(opening)) {
                return true
            }
            val tocJoined = tocTitles.joinToString("\n")
            val imradHits = paperSectionHeading.count { re ->
                re.containsMatchIn(tocJoined) || re.containsMatchIn(sample)
            }
            if (structuredPaperMeta.containsMatchIn(opening) && imradHits >= 2) {
                return true
            }
            return (format.isBlank() || format.equals("pdf", ignoreCase = true)) &&
                pageCount in 1..50 &&
                imradHits >= 4 &&
                research.containsMatchIn(opening)
        }
    }
}
