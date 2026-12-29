package dev.brahmkshatriya.echo.extension.nalivypodcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RssFeedTest {

    private val rss = """<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <channel>
            <title>Test Show</title>
            <description>Un programma di prova</description>
            <itunes:author>TheNewGessiko</itunes:author>
            <itunes:image href="https://example.test/cover.jpg"/>
            <item>
                <title>Episodio 1</title>
                <guid>ep-1</guid>
                <pubDate>Mon, 01 Dec 2026 10:00:00 +0000</pubDate>
                <itunes:duration>12:34</itunes:duration>
                <enclosure url="https://example.test/ep1.mp3" type="audio/mpeg" length="1234"/>
                <description>&lt;p&gt;Primo episodio&lt;/p&gt;</description>
            </item>
            <item>
                <title>Episodio 2</title>
                <guid>ep-2</guid>
                <itunes:duration>1:00:05</itunes:duration>
                <enclosure url="https://example.test/ep2.mp3" type="audio/mpeg" length="1234"/>
            </item>
            <item>
                <title>Senza audio</title>
                <guid>ep-3</guid>
            </item>
        </channel>
        </rss>"""

    @Test
    fun parsesRssShowAndEpisodes() {
        val (show, episodes) = RssFeed.parse(rss, "https://example.test/feed.xml")
        assertEquals("Test Show", show.title)
        assertEquals("TheNewGessiko", show.author)
        assertEquals("https://example.test/cover.jpg", show.artwork)
        assertEquals("Un programma di prova", show.description)
        assertEquals(2, episodes.size)
        assertEquals("Episodio 1", episodes[0].title)
        assertEquals("https://example.test/ep1.mp3", episodes[0].enclosure)
        assertEquals(754_000L, episodes[0].durationMs)
        assertEquals("Primo episodio", episodes[0].description)
        assertEquals(3_605_000L, episodes[1].durationMs)
        assertEquals("https://example.test/cover.jpg", episodes[1].artwork)
        assertTrue(episodes[0].id != episodes[1].id)
        assertEquals(RssFeed.showId("https://example.test/feed.xml"), RssFeed.showId("https://example.test/feed.xml"))
        assertNotEquals(RssFeed.showId("https://example.test/feed.xml"), RssFeed.showId("https://example.test/other.xml"))
    }

    @Test
    fun parsesAtomFeed() {
        val atom = """<?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Atom Show</title>
              <subtitle>Show in Atom</subtitle>
              <author><name>Autore</name></author>
              <logo>https://example.test/logo.png</logo>
              <entry>
                <id>tag:example.test,2026:1</id>
                <title>Atom Episode</title>
                <published>2026-12-01T10:00:00Z</published>
                <link rel="enclosure" href="https://example.test/atom1.mp3" type="audio/mpeg"/>
              </entry>
            </feed>"""
        val (show, episodes) = RssFeed.parse(atom, "https://example.test/atom.xml")
        assertEquals("Atom Show", show.title)
        assertEquals("Autore", show.author)
        assertEquals(1, episodes.size)
        assertEquals("Atom Episode", episodes[0].title)
        assertEquals("https://example.test/atom1.mp3", episodes[0].enclosure)
    }

    @Test
    fun rejectsBrokenXml() {
        val error = runCatching { RssFeed.parse("<rss><channel>", "https://example.test/feed.xml") }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
    }
}
