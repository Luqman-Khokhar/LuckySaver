package com.luqman.luckysaver.core

import java.time.OffsetDateTime

/** A channel page link: @handle, /channel/UC..., /c/name or /user/name. Videos and playlists are not channels. */
object YtChannelParser {
    private val channelUrl = Regex(
        """https?://(?:(?:www|m)\.)?youtube\.com/(@[A-Za-z0-9._-]+|channel/UC[A-Za-z0-9_-]{22}|c/[^/?#\s]+|user/[^/?#\s]+)""",
        RegexOption.IGNORE_CASE,
    )

    /** The channel's own page, which is what the extractor wants; null when the text has none. */
    fun parse(input: String): String? =
        channelUrl.find(input.trim())?.groupValues?.get(1)?.let { "https://www.youtube.com/$it" }
}

/** One upload as listed in a channel's public feed. */
data class YtFeedEntry(val videoId: String, val title: String, val channel: String, val publishedAtMs: Long)

/**
 * A channel's Atom feed lists its latest ~15 uploads without any login or account. Reading it is
 * one plain GET, which is why watching a YouTube channel costs nothing the way an Instagram check does.
 */
object YtFeed {
    fun url(channelId: String) = "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"

    private val entry = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
    private val videoId = Regex("<yt:videoId>([A-Za-z0-9_-]{11})</yt:videoId>")
    private val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
    private val author = Regex("<author>\\s*<name>(.*?)</name>", RegexOption.DOT_MATCHES_ALL)
    private val published = Regex("<published>(.*?)</published>")

    /** Newest first, as the feed has them. Entries missing an id or a readable date are dropped. */
    fun parse(xml: String): List<YtFeedEntry> = entry.findAll(xml).mapNotNull { m ->
        val body = m.groupValues[1]
        val id = videoId.find(body)?.groupValues?.get(1) ?: return@mapNotNull null
        val at = published.find(body)?.groupValues?.get(1)
            ?.let { runCatching { OffsetDateTime.parse(it.trim()).toInstant().toEpochMilli() }.getOrNull() }
            ?: return@mapNotNull null
        YtFeedEntry(
            videoId = id,
            title = unescape(title.find(body)?.groupValues?.get(1).orEmpty()).trim().ifBlank { id },
            channel = unescape(author.find(body)?.groupValues?.get(1).orEmpty()).trim(),
            publishedAtMs = at,
        )
    }.toList()

    /**
     * Uploads to save: published after the channel was added (never the back catalogue), and not
     * already known. Returned oldest first, so they save in the order they were posted.
     */
    fun newEntries(entries: List<YtFeedEntry>, addedAtMs: Long, known: Set<String>): List<YtFeedEntry> =
        entries.filter { it.publishedAtMs > addedAtMs && it.videoId !in known }.sortedBy { it.publishedAtMs }

    private fun unescape(s: String) = s
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&#39;", "'").replace("&amp;", "&")
}
