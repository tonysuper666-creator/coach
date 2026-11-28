package com.coach.desktop.books

/** Evidence both recommendation screens can read from an imported book, including offline. */
internal data class BookReadingGenre(val reason: String, val detail: ExplainDetailLevel) {
    companion object {
        const val SAMPLE_CHARS = 3000
        const val OPENING_PAGES = 8

        // Long novels often open with a publisher's notice or a preface. Probe across the body too.
        fun bodyPages(pageCount: Int): List<Int> =
            (1..12).map { 1 + (pageCount - 1) * it / 13 }.distinct().filter { it > OPENING_PAGES }

        private val abstract = Regex("""(?im)^\h*(?:abstract\b|摘\h*要)""")
        private val research = Regex("""(?i)\b(?:this (?:paper|study)|we (?:propose|present|introduce|evaluate)|arxiv|keywords|proceedings|introduction)\b|关键词|本文""")
        private val essayTitle = Regex("""(?i)\bessays?\b|散文|随笔|隨筆""")
        private val dialogueTitle = Regex("""(?i)\bdialog(?:ue)?s\b|对话录|對話錄""")
        private val fictionTitle = Regex("""(?i)\b(?:novel|fiction|stories)\b|小说|小說""")
        private val speech = Regex("""\b(?:said|says|replied|cried|answered|whispered|exclaimed)\s+(?:he|she|I|the \w+|[A-Z]\w+)\b|\b(?:[Hh]e|[Ss]he|I)\s+(?:said|replied|cried|answered)\b""")
        private val detective = Regex("""(?i)\b(?:detective|clues?)\b""")
        private val whaling = Regex("""(?i)\b(?:whaling|whales?)\b""")
        private val sayings = Regex("""(?:子|孔子|子貢|子贡|子路|顏淵|颜渊)曰""")

        fun detect(title: String, opening: String, body: String, materialKind: String?): BookReadingGenre? {
            val name = title.replace(Regex("""[-_]+"""), " ")
            val book = title.takeIf { it.isNotBlank() }?.let { "《$it》" }.orEmpty()
            val sample = "$opening\n$body"
            fun literary(advice: String) = BookReadingGenre(book + advice, ExplainDetailLevel.ORIGINAL_ONLY)

            if (materialKind.equals("PAPER", true) ||
                (abstract.containsMatchIn(opening) && research.containsMatchIn(opening))
            ) {
                val front = opening.take(SAMPLE_CHARS).lowercase().replace(Regex("""\s+"""), " ")
                val heading = front.substringBefore("abstract")
                val focus = when {
                    "field study" in heading -> "对照实地研究的样本和结果，看结论适用于哪些情形。"
                    "student modeling" in heading -> "先弄清学生模型如何建立，再看模拟结果能支持哪些结论。"
                    "difficulty" in heading -> "先看研究怎样定义难度，再对照评价指标读结果。"
                    "bloom" in heading && "teachers" in heading -> "先看教师怎样用认知层级设计测验，再读研究如何评价这些题。"
                    "bloom" in heading -> "读方法时记下认知层级如何划分，再对照各层的评价结果。"
                    "useful" in heading && "questions" in heading -> "先弄清题目的有用性由谁评、怎样评，再读评价结果。"
                    else -> "先从摘要找出研究问题，再看作者用了什么证据、得出了什么结论。"
                }
                return BookReadingGenre(book + "是一篇论文。" + focus, ExplainDetailLevel.BRIEF)
            }
            if (sayings.findAll(sample).take(3).count() == 3) {
                return literary("是语录体古籍。每读一则，先辨明谁在说、回应谁，再用自己的话解释这句话。")
            }
            if (dialogueTitle.containsMatchIn(name)) {
                return literary("以对话展开思辨。读一段，先说出谈论的问题，再看作者怎样回应。")
            }
            if (essayTitle.containsMatchIn(name)) {
                return literary("是散文随笔。读完一篇，挑出作者用的一个例子，说说它怎样引出这一篇的想法。")
            }
            if ((fictionTitle.containsMatchIn(name) && !fictionTitle.matches(name.trim())) ||
                (speech.findAll(sample).take(3).count() == 3 && sample.any { it in "“”\"" })
            ) {
                val advice = when {
                    detective.containsMatchIn(sample) ->
                        "读到线索时先猜它说明了什么，揭晓后再回看人物的推理。"
                    whaling.containsMatchIn(sample) ->
                        "沿航程读下去，把捕鲸见闻和人物的行动联系起来。"
                    else -> "读完一个场景，回想谁对谁说了什么，人物关系又怎样变了。"
                }
                return literary("是小说。" + advice)
            }
            return null
        }
    }
}
