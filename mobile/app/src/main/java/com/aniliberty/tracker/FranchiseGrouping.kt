package com.aniliberty.tracker

data class WatchedGroup(
    val key: String,
    val title: String,
    val items: MutableList<Pair<Int, WatchedEntry>>
)

object FranchiseGrouping {

    private val seasonSuffixWords = setOf("сезон", "season", "часть", "part", "cour")

    private val serviceWords = listOf(
        "сезон", "season", "часть", "part", "фильм", "movie",
        "ova", "oad", "ona", "спецвыпуск", "спешл", "special",
        "экстра", "extra", "recap", "рекап", "сд драма", "тв", "tv"
    )

    private val mediaKeywords = setOf(
        "спецвыпуск", "спешл", "special", "экстра", "extra",
        "recap", "рекап", "ona", "ova", "oad", "фильм", "movie"
    )

    private val romanNumerals = setOf("II", "III", "IV", "V", "VI", "VII", "VIII")

    private val ordinalEndings = setOf("st", "nd", "rd", "th", "-й", "-ый", "-ой", "-я", "-е")

    fun extractFranchiseName(title: String): String {
        val trimmed = title.trim().trimEnd('.').trim()
        val lower = trimmed.lowercase()

        if (lower.startsWith("этот глупый свин не понимает")) {
            return "Этот глупый свин не понимает мечту девочки-зайки"
        }
        if (lower.startsWith("мастера меча онлайн")) {
            return "Мастера меча онлайн"
        }
        if (lower.startsWith("как и ожидалось, моя школьная романтическая жизнь не удалась")) {
            return "Как и ожидалось, моя школьная романтическая жизнь не удалась"
        }

        var s = trimmed
        val sub = splitSubtitle(s)
        if (sub != null) {
            val (left, right) = sub
            val rightLower = right.trim().lowercase()
            val leftStripped = stripTrailingSeasonSuffixes(left)
            if (isSeasonOrMediaSuffix(rightLower) || leftStripped != left.trim()) {
                s = leftStripped
            }
        }

        return stripTrailingSeasonSuffixes(s)
    }

    private fun stripTrailingSeasonSuffixes(input: String): String {
        var s = input.trim()

        while (true) {
            val prev = s
            s = s.trimEnd { it.isWhitespace() || it == ':' || it == '-' || it == '—' || it == '–' || it == '.' }

            if (s.endsWith(')')) {
                val open = s.lastIndexOf('(')
                if (open >= 0) {
                    val inner = s.substring(open + 1, s.length - 1).trim().lowercase()
                    if (isSeasonOrMediaSuffix(inner)) {
                        s = s.substring(0, open)
                        continue
                    }
                }
            }

            val sub = splitSubtitle(s)
            if (sub != null) {
                val (left, right) = sub
                if (isSeasonOrMediaSuffix(right.trim().lowercase())) {
                    s = left.trim()
                    continue
                }
            }

            var stripped = false

            // "... <word> <number>" e.g. "Season 2", "Сезон 3", "Part 2", "Часть 2"
            val lastTok = splitLastToken(s)
            if (lastTok != null) {
                val (beforeNum, numToken) = lastTok
                if (isNumberOrRoman(numToken)) {
                    val prevTok = splitLastToken(beforeNum)
                    if (prevTok != null) {
                        val (beforeWord, wordToken) = prevTok
                        if (seasonSuffixWords.contains(wordToken.lowercase())) {
                            s = beforeWord
                            stripped = true
                        }
                    }
                }
            }

            // "... <number> сезон/season/часть/part"
            if (!stripped && lastTok != null) {
                val (beforeWord, wordToken) = lastTok
                if (seasonSuffixWords.contains(wordToken.lowercase())) {
                    val prevTok = splitLastToken(beforeWord)
                    if (prevTok != null) {
                        val (beforeNum, numToken) = prevTok
                        if (isOrdinalOrNumber(numToken)) {
                            s = beforeNum
                            stripped = true
                        }
                    }
                }
            }

            // "... ТВ-2" / "TV-2" / "ТВ 2" / "TV 2"
            if (!stripped && lastTok != null) {
                val (beforeLast, lastToken) = lastTok
                val lastLower = lastToken.lowercase()
                if (lastLower.startsWith("тв-")
                    || lastLower.startsWith("tv-")
                    || (lastLower.startsWith("тв") && lastLower.length > 2 && lastLower.substring(2).all { it in '0'..'9' })
                    || (lastLower.startsWith("tv") && lastLower.length > 2 && lastLower.substring(2).all { it in '0'..'9' })
                ) {
                    s = beforeLast
                    stripped = true
                } else if (isNumberOrRoman(lastToken)) {
                    val prevTok = splitLastToken(beforeLast)
                    if (prevTok != null) {
                        val (beforeTv, tvToken) = prevTok
                        val tvLower = tvToken.lowercase()
                        if (tvLower == "тв" || tvLower == "tv") {
                            s = beforeTv
                            stripped = true
                        }
                    }
                }
            }

            // Trailing media word + optional number
            if (!stripped && lastTok != null) {
                val (beforeLast, lastToken) = lastTok
                val lastLower = lastToken.lowercase()
                if (beforeLast.isNotBlank() && mediaKeywords.contains(lastLower)) {
                    s = beforeLast
                    stripped = true
                } else if (isNumberOrRoman(lastToken)) {
                    val prevTok = splitLastToken(beforeLast)
                    if (prevTok != null) {
                        val (beforeMedia, mediaToken) = prevTok
                        if (beforeMedia.isNotBlank() && mediaKeywords.contains(mediaToken.lowercase())) {
                            s = beforeMedia
                            stripped = true
                        }
                    }
                }
            }

            // Trailing standalone season number or Roman numeral
            if (!stripped && lastTok != null) {
                val (beforeNum, numToken) = lastTok
                val beforeTrimmed = beforeNum.trim()
                if (beforeTrimmed.isNotEmpty() && isNumberOrRoman(numToken)) {
                    val parsed = numToken.toIntOrNull()
                    val isSmallNum = if (parsed != null) parsed in 2 until 50 else true
                    if (isSmallNum) {
                        s = beforeTrimmed
                    }
                }
            }

            s = s.trimEnd { it.isWhitespace() || it == ':' || it == '-' || it == '—' || it == '–' || it == '.' }

            if (s == prev || s.isEmpty()) {
                if (s.isEmpty()) s = prev
                break
            }
        }

        return s
    }

    fun splitSubtitle(s: String): Pair<String, String>? {
        val separators = listOf(":", ". ", " - ", " — ", " – ")
        var bestPos = -1
        var bestLen = 0
        for (sep in separators) {
            val pos = s.lastIndexOf(sep)
            if (pos > bestPos) {
                bestPos = pos
                bestLen = sep.length
            }
        }
        if (bestPos < 0) return null
        val left = s.substring(0, bestPos).trim()
        val right = s.substring(bestPos + bestLen).trim()
        return if (left.isEmpty() || right.isEmpty()) null else left to right
    }

    private fun splitLastToken(s: String): Pair<String, String>? {
        val trimmed = s.trimEnd()
        val idx = trimmed.indexOfLast { it.isWhitespace() }
        if (idx < 0) return null
        return trimmed.substring(0, idx).trimEnd() to trimmed.substring(idx + 1)
    }

    private fun isNumberOrRoman(tok: String): Boolean {
        val clean = tok.trim { it == '.' || it == ',' || it == ':' }
        if (clean.isEmpty()) return false
        if (clean.all { it in '0'..'9' }) return true
        return romanNumerals.contains(clean.uppercase())
    }

    private fun isOrdinalOrNumber(tok: String): Boolean {
        val lower = tok.lowercase()
        val digitsPrefix = lower.takeWhile { it in '0'..'9' }
        if (digitsPrefix.isEmpty()) return false
        val rest = lower.substring(digitsPrefix.length)
        return rest.isEmpty() || ordinalEndings.contains(rest)
    }

    private fun isSeasonOrMediaSuffix(inner: String): Boolean {
        val trimmed = inner.trim()
        if (trimmed.isEmpty()) return false
        if (serviceWords.any { trimmed.contains(it) }) return true
        return isNumberOrRoman(trimmed) || isOrdinalOrNumber(trimmed)
    }

    fun groupWatchedIndexed(indexed: List<Pair<Int, WatchedEntry>>): List<WatchedGroup> {
        val extracted = indexed.map { extractFranchiseName(it.second.title) }
        val knownKeys = extracted.map { it.lowercase() }.toHashSet()

        val groups = ArrayList<WatchedGroup>()
        val indexByKey = HashMap<String, Int>()

        for ((pos, pair) in indexed.withIndex()) {
            val (origIdx, entry) = pair
            var base = extracted[pos]
            var key = base.lowercase()

            val sub = splitSubtitle(base)
            if (sub != null) {
                val leftBase = extractFranchiseName(sub.first)
                val leftKey = leftBase.lowercase()
                if (knownKeys.contains(leftKey)) {
                    base = leftBase
                    key = leftKey
                }
            }

            val existingIdx = indexByKey[key]
            if (existingIdx != null) {
                groups[existingIdx].items.add(origIdx to entry)
            } else {
                indexByKey[key] = groups.size
                groups.add(
                    WatchedGroup(
                        key = key,
                        title = base,
                        items = mutableListOf(origIdx to entry)
                    )
                )
            }
        }

        return groups
    }

    fun groupWatched(entries: List<WatchedEntry>): List<WatchedGroup> {
        return groupWatchedIndexed(entries.mapIndexed { idx, entry -> idx to entry })
    }
}
