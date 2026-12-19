package com.luqman.luckysaver.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YtChannelParserTest {
    private val uc = "UC_x5XG1OV2P6uZZ5FSM9Ttw"

    @Test fun handle() = assertEquals("https://www.youtube.com/@GoogleDevelopers", YtChannelParser.parse("https://www.youtube.com/@GoogleDevelopers"))
    @Test fun handleWithTab() = assertEquals("https://www.youtube.com/@a.b_c", YtChannelParser.parse("https://youtube.com/@a.b_c/videos?si=x"))
    @Test fun channelId() = assertEquals("https://www.youtube.com/channel/$uc", YtChannelParser.parse("https://m.youtube.com/channel/$uc"))
    @Test fun customUrl() = assertEquals("https://www.youtube.com/c/Name", YtChannelParser.parse("https://www.youtube.com/c/Name/featured"))
    @Test fun legacyUser() = assertEquals("https://www.youtube.com/user/Name", YtChannelParser.parse("https://www.youtube.com/user/Name"))
    @Test fun inShareText() = assertEquals("https://www.youtube.com/@x", YtChannelParser.parse("Check this out https://www.youtube.com/@x"))
    @Test fun badChannelId() = assertNull(YtChannelParser.parse("https://www.youtube.com/channel/UCshort"))
    @Test fun videoIsNotAChannel() = assertNull(YtChannelParser.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
    @Test fun playlistIsNotAChannel() = assertNull(YtChannelParser.parse("https://www.youtube.com/playlist?list=PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf"))
    @Test fun notYouTube() = assertNull(YtChannelParser.parse("https://example.com/@x"))
    @Test fun routesAsYouTube() = assertEquals(LinkPlatform.YOUTUBE, Links.platformOf("https://www.youtube.com/@x"))
}

class YtFeedTest {
    private fun entry(id: String, title: String, published: String, author: String = "Chan") = """
        <entry>
          <id>yt:video:$id</id>
          <yt:videoId>$id</yt:videoId>
          <title>$title</title>
          <author><name>$author</name><uri>https://www.youtube.com/channel/UCx</uri></author>
          <published>$published</published>
          <updated>$published</updated>
        </entry>"""

    private val feed = """<?xml version="1.0"?>
        <feed>
          <title>Chan</title>
          <author><name>Chan</name></author>
          <published>2007-08-23T00:34:43+00:00</published>
          ${entry("AAAAAAAAAAA", "Newest &amp; best", "2026-12-17T20:00:13+00:00")}
          ${entry("BBBBBBBBBBB", "Older", "2026-12-10T08:00:00+00:00")}
          ${entry("CCCCCCCCCCC", "Oldest", "2026-11-01T08:00:00+00:00")}
        </feed>"""

    private fun ms(iso: String) = java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    @Test fun readsEntriesNotTheFeedHeader() {
        val entries = YtFeed.parse(feed)
        assertEquals(listOf("AAAAAAAAAAA", "BBBBBBBBBBB", "CCCCCCCCCCC"), entries.map { it.videoId })
        assertEquals("Chan", entries[0].channel)
        assertEquals(ms("2026-12-17T20:00:13+00:00"), entries[0].publishedAtMs)
    }

    @Test fun unescapesTitles() = assertEquals("Newest & best", YtFeed.parse(feed)[0].title)

    @Test fun dropsEntriesWithoutAnIdOrDate() {
        val broken = "<entry><title>x</title><published>2026-12-17T20:00:13+00:00</published></entry>" +
            "<entry><yt:videoId>DDDDDDDDDDD</yt:videoId><title>y</title></entry>"
        assertEquals(emptyList<YtFeedEntry>(), YtFeed.parse(broken))
    }

    @Test fun emptyOrGarbageFeedYieldsNothing() {
        assertEquals(emptyList<YtFeedEntry>(), YtFeed.parse(""))
        assertEquals(emptyList<YtFeedEntry>(), YtFeed.parse("<html>blocked</html>"))
    }

    @Test fun newEntriesSkipTheBackCatalogue() {
        val entries = YtFeed.parse(feed)
        val added = ms("2026-12-05T00:00:00+00:00")
        assertEquals(listOf("BBBBBBBBBBB", "AAAAAAAAAAA"), YtFeed.newEntries(entries, added, emptySet()).map { it.videoId })
    }

    @Test fun newEntriesSkipKnownVideos() {
        val entries = YtFeed.parse(feed)
        val fresh = YtFeed.newEntries(entries, 0, setOf("BBBBBBBBBBB"))
        assertEquals(listOf("CCCCCCCCCCC", "AAAAAAAAAAA"), fresh.map { it.videoId })
    }

    @Test fun nothingNewWhenAddedAfterTheLatestUpload() =
        assertEquals(emptyList<YtFeedEntry>(), YtFeed.newEntries(YtFeed.parse(feed), ms("2027-01-01T00:00:00+00:00"), emptySet()))

    @Test fun feedUrl() = assertEquals("https://www.youtube.com/feeds/videos.xml?channel_id=UCabc", YtFeed.url("UCabc"))
}
