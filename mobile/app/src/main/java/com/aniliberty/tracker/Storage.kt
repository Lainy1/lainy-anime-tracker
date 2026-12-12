package com.aniliberty.tracker

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object Storage {
    private const val WATCHED_CACHE_FILE = "watched_cache.json"

    private fun cacheFile(context: Context): File = File(context.filesDir, WATCHED_CACHE_FILE)

    fun loadWatched(context: Context): MutableList<WatchedEntry> {
        val file = cacheFile(context)
        if (!file.exists()) return mutableListOf()
        return try {
            val raw = file.readText(Charsets.UTF_8)
            WatchedEntry.listFromJsonString(raw)
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveWatched(context: Context, entries: List<WatchedEntry>) {
        try {
            cacheFile(context).writeText(WatchedEntry.listToJsonString(entries), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun clearWatchedCache(context: Context) {
        try {
            cacheFile(context).delete()
        } catch (_: Exception) {
        }
    }

    fun normalizeTitleKey(title: String): String {
        return title.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").lowercase()
    }

    fun buildExportTxt(entries: List<WatchedEntry>): String {
        val groups = FranchiseGrouping.groupWatched(entries)
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val dateStr = sdf.format(Date())

        val sb = StringBuilder()
        sb.append("Список просмотренных аниме (Lainy Anime Tracker)\r\n")
        sb.append("Дата выгрузки: ").append(dateStr).append("\r\n")
        sb.append("Всего категорий: ").append(groups.size).append(" (тайтлов: ").append(entries.size).append(")\r\n\r\n")

        for ((idx, group) in groups.withIndex()) {
            if (group.items.size == 1) {
                sb.append(idx + 1).append(". ").append(group.items[0].second.title).append("\r\n")
            } else {
                sb.append(idx + 1).append(". ").append(group.title).append(" (").append(group.items.size).append(")\r\n")
                for ((_, entry) in group.items) {
                    sb.append("   • ").append(entry.title).append("\r\n")
                }
            }
        }
        return sb.toString()
    }

    private fun isServiceOrSeparatorLine(trimmed: String): Boolean {
        if (trimmed.isEmpty()) return true
        if (trimmed.all { it == '-' || it == '=' || it == '_' || it == '─' || it == '═' }) {
            return true
        }
        val lower = trimmed.lowercase()
        return lower.startsWith("список просмотренн")
            || lower == "дата"
            || lower.startsWith("дата ")
            || lower.startsWith("дата:")
            || lower.startsWith("дата\t")
            || lower.startsWith("всего категорий")
            || lower.startsWith("всего тайтлов")
            || lower.startsWith("всего аниме")
            || lower.startsWith("экспортировано")
    }

    private fun cleanTitlePrefixes(line: String): String {
        var s = line.trim()
        val markers = charArrayOf('▶', '▼', '▸', '▾', '•')
        val bullets = listOf("- ", "* ", "— ", "– ", "-\t", "*\t", "—\t", "–\t")

        while (true) {
            val prev = s
            s = s.trimStart()

            for (m in markers) {
                if (s.startsWith(m)) {
                    s = s.substring(1).trimStart()
                }
            }

            for (b in bullets) {
                if (s.startsWith(b)) {
                    s = s.substring(b.length).trimStart()
                }
            }

            val digitLen = s.takeWhile { it in '0'..'9' }.length
            if (digitLen > 0 && digitLen < s.length) {
                val nextCh = s[digitLen]
                if (nextCh == '.' || nextCh == ')') {
                    val rest = s.substring(digitLen + 1)
                    if (rest.isEmpty() || rest[0].isWhitespace()) {
                        s = rest.trimStart()
                    }
                }
            }

            if (s == prev) break
        }

        return s.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun endsWithCountParens(title: String): Boolean {
        val trimmed = title.trimEnd()
        if (!trimmed.endsWith(')')) return false
        val openIdx = trimmed.lastIndexOf('(')
        if (openIdx < 0) return false
        val inner = trimmed.substring(openIdx + 1, trimmed.length - 1).trim()
        return inner.isNotEmpty() && inner.all { it in '0'..'9' }
    }

    fun parseWatchedTxt(content: String): List<String> {
        val cleanContent = if (content.startsWith('\uFEFF')) content.substring(1) else content
        val meaningful = ArrayList<Pair<Int, String>>()

        for (rawLine in cleanContent.lines()) {
            val trimmed = rawLine.trim()
            if (!isServiceOrSeparatorLine(trimmed)) {
                val indent = rawLine.length - rawLine.trimStart().length
                meaningful.add(indent to trimmed)
            }
        }

        val titles = ArrayList<String>()
        for (i in meaningful.indices) {
            val (indent, trimmed) = meaningful[i]
            val cleaned = cleanTitlePrefixes(trimmed)
            if (cleaned.isEmpty()) continue

            val hasIndentedChildren = i + 1 < meaningful.size && meaningful[i + 1].first > indent
            if (endsWithCountParens(cleaned) && hasIndentedChildren) {
                continue
            }
            titles.add(cleaned)
        }
        return titles
    }

    fun importWatchedTxt(content: String, existing: MutableList<WatchedEntry>): Int {
        val parsedTitles = parseWatchedTxt(content)
        val seen = existing.map { normalizeTitleKey(it.title) }.toHashSet()
        var added = 0

        for (title in parsedTitles) {
            val key = normalizeTitleKey(title)
            if (key.isEmpty() || !seen.add(key)) continue
            existing.add(
                WatchedEntry(
                    id = 0L,
                    source = AnimeSource.AniLiberty,
                    title = title
                )
            )
            added++
        }
        return added
    }
}
