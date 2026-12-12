package com.aniliberty.tracker

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object Storage {
    private const val WATCHED_CACHE_FILE = "watched_cache.json"
    private const val SYNC_PREFS = "aniliberty_sync"
    private const val KEY_LOCAL_UPDATED_AT = "local_updated_at"
    private const val KEY_LAST_SYNCED_AT = "last_synced_at"

    private fun cacheFile(context: Context): File = File(context.filesDir, WATCHED_CACHE_FILE)

    fun loadLocalUpdatedAt(context: Context): Long {
        return context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LOCAL_UPDATED_AT, 0L)
    }

    fun saveSyncMeta(context: Context, localUpdatedAt: Long, lastSyncedAt: Long) {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LOCAL_UPDATED_AT, localUpdatedAt)
            .putLong(KEY_LAST_SYNCED_AT, lastSyncedAt)
            .apply()
    }

    fun clearSyncMeta(context: Context) {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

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
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val dateStr = sdf.format(Date())

        val sb = StringBuilder()
        sb.append("Список аниме (Lainy Anime Tracker)\r\n")
        sb.append("Дата выгрузки: ").append(dateStr).append("\r\n")
        sb.append("Всего тайтлов: ").append(entries.size).append("\r\n\r\n")

        val sections = listOf(
            STATUS_WATCHING to "[Смотрю]",
            STATUS_PLANNED to "[В планах]",
            STATUS_WATCHED to "[Просмотрено]",
            STATUS_DROPPED to "[Брошено]"
        )

        for ((statusKey, header) in sections) {
            val sectionEntries = entries.filter { normalizeStatus(it.status) == statusKey }
            if (sectionEntries.isEmpty()) continue
            val groups = FranchiseGrouping.groupWatched(sectionEntries)
            sb.append(header).append("\r\n")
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
            sb.append("\r\n")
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
            || lower.startsWith("список аниме")
            || lower == "дата"
            || lower.startsWith("дата ")
            || lower.startsWith("дата:")
            || lower.startsWith("дата\t")
            || lower.startsWith("всего категорий")
            || lower.startsWith("всего тайтлов")
            || lower.startsWith("всего аниме")
            || lower.startsWith("экспортировано")
    }

    private fun parseStatusSectionTag(trimmed: String): String? = when (trimmed.trim().lowercase()) {
        "[смотрю]" -> STATUS_WATCHING
        "[в планах]" -> STATUS_PLANNED
        "[просмотрено]" -> STATUS_WATCHED
        "[брошено]" -> STATUS_DROPPED
        else -> null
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

    fun parseWatchedTxtWithStatus(content: String): List<Pair<String, String>> {
        val cleanContent = if (content.startsWith('\uFEFF')) content.substring(1) else content
        val meaningful = ArrayList<Pair<Int, String>>()

        for (rawLine in cleanContent.lines()) {
            val trimmed = rawLine.trim()
            if (!isServiceOrSeparatorLine(trimmed)) {
                val indent = rawLine.length - rawLine.trimStart().length
                meaningful.add(indent to trimmed)
            }
        }

        var currentStatus = STATUS_WATCHED
        val items = ArrayList<Pair<String, String>>()
        for (i in meaningful.indices) {
            val (indent, trimmed) = meaningful[i]
            val tagStatus = parseStatusSectionTag(trimmed)
            if (tagStatus != null) {
                currentStatus = tagStatus
                continue
            }
            val cleaned = cleanTitlePrefixes(trimmed)
            if (cleaned.isEmpty()) continue

            val hasIndentedChildren = i + 1 < meaningful.size &&
                parseStatusSectionTag(meaningful[i + 1].second) == null &&
                meaningful[i + 1].first > indent
            if (endsWithCountParens(cleaned) && hasIndentedChildren) {
                continue
            }
            items.add(cleaned to currentStatus)
        }
        return items
    }

    fun parseWatchedTxt(content: String): List<String> =
        parseWatchedTxtWithStatus(content).map { it.first }

    fun importWatchedTxt(content: String, existing: MutableList<WatchedEntry>): Int {
        val parsedItems = parseWatchedTxtWithStatus(content)
        val seen = existing.map { normalizeTitleKey(it.title) }.toHashSet()
        var added = 0

        for ((title, status) in parsedItems) {
            val key = normalizeTitleKey(title)
            if (key.isEmpty() || !seen.add(key)) continue
            existing.add(
                WatchedEntry(
                    id = 0L,
                    source = AnimeSource.AniLiberty,
                    title = title,
                    status = status
                )
            )
            added++
        }
        return added
    }
}
