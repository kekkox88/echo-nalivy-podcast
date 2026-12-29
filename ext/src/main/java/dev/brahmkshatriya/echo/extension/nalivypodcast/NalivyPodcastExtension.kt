package dev.brahmkshatriya.echo.extension.nalivypodcast

import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.FollowClient
import dev.brahmkshatriya.echo.common.clients.HomeFeedClient
import dev.brahmkshatriya.echo.common.clients.LibraryFeedClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.common.models.NetworkRequest.Companion.toGetRequest
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Streamable.Media.Companion.toMedia
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Nalivy Podcast: RSS / Atom podcasts in Echo.
 * A show is an Echo Playlist, an episode is an Echo Track whose audio is the direct enclosure URL.
 * Show search uses the iTunes Search directory; audio always comes from the publisher's feed.
 * Extension id: nalivy_podcast (it lives next to Nalivy Core and the other music extensions).
 */
class NalivyPodcastExtension : ExtensionClient, SearchFeedClient, HomeFeedClient, LibraryFeedClient,
    PlaylistClient, TrackClient, FollowClient {

    private var settings: Settings? = null
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val shows = LinkedHashMap<String, Show>()

    override fun setSettings(settings: Settings) {
        this.settings = settings
    }

    override suspend fun getSettingItems(): List<Setting> = emptyList()

    // ── Followed shows (stored in the extension settings) ─────────────────────────

    private fun followedShows(): List<Show> {
        val raw = runCatching { settings?.getString("followed") }.getOrNull().orEmpty()
        if (raw.isBlank()) return emptyList()
        val array = runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val feed = obj["feed"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!feed.startsWith("http")) return@mapNotNull null
            Show(
                feedUrl = feed,
                title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Podcast" },
                author = obj["author"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                artwork = obj["art"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                description = obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
            )
        }
    }

    private fun saveFollowed(list: List<Show>) {
        val array = buildJsonArray {
            for (show in list.distinctBy { it.feedUrl }) {
                add(buildJsonObject {
                    put("feed", show.feedUrl)
                    put("title", show.title)
                    put("author", show.author)
                    put("art", show.artwork)
                    put("desc", show.description.take(1000))
                })
            }
        }
        runCatching { settings?.putString("followed", array.toString()) }
    }

    // ── Mapping ────────────────────────────────────────────────────────────────────

    private fun showPlaylist(show: Show): Playlist {
        shows[RssFeed.showId(show.feedUrl)] = show
        return Playlist(
            id = RssFeed.showId(show.feedUrl),
            title = show.title,
            isEditable = false,
            isPrivate = false,
            cover = show.artwork.takeIf { it.startsWith("http") }?.toImageHolder(crop = true),
            authors = listOf(Artist(id = "podcast-author:" + RssFeed.sha1(show.author.lowercase()), name = show.author.ifBlank { "Podcast" })),
            description = show.description.take(2000),
            extras = mapOf(
                "feed" to show.feedUrl,
                "showTitle" to show.title,
                "showAuthor" to show.author,
                "showArt" to show.artwork,
                "showDesc" to show.description.take(1000)
            )
        )
    }

    private fun showOf(playlist: Playlist): Show {
        shows[playlist.id]?.let { return it }
        RssFeed.showFromPlaylistId(playlist.id, playlist.extras)?.let {
            shows[playlist.id] = it
            return it
        }
        throw IllegalStateException("Nalivy Podcast: show feed not found. Search the show again.")
    }

    private fun streamableOf(episode: Episode): Streamable = Streamable.server(
        id = "podcast:" + RssFeed.sha1(episode.enclosure),
        quality = 30,
        title = "RSS",
        extras = mapOf("url" to episode.enclosure, "mime" to episode.mime)
    )

    private fun episodeTrack(show: Show, episode: Episode): Track = Track(
        id = episode.id,
        title = episode.title,
        artists = listOf(Artist(id = RssFeed.showId(show.feedUrl), name = show.title)),
        cover = episode.artwork.takeIf { it.startsWith("http") }?.toImageHolder(crop = true),
        duration = episode.durationMs.takeIf { it > 0 },
        extras = mapOf(
            "feed" to show.feedUrl,
            "show" to show.title,
            "enc" to episode.enclosure,
            "desc" to episode.description.take(1500),
            "published" to episode.published.take(64)
        ),
        streamables = listOf(streamableOf(episode))
    )

    private fun showShelf(id: String, title: String, list: List<Show>): Shelf =
        Shelf.Lists.Items(
            id = id,
            title = title,
            list = list.map { showPlaylist(it) },
            type = Shelf.Lists.Type.Linear
        )

    // ── SearchFeedClient ───────────────────────────────────────────────────────────

    override suspend fun loadSearchFeed(query: String): Feed<Shelf> = withContext(Dispatchers.IO) {
        val text = query.trim()
        if (text.isEmpty()) return@withContext emptyList<Shelf>().toFeed()
        if (text.startsWith("http://") || text.startsWith("https://")) {
            val (show, _) = runCatching { RssFeed.load(text) }.getOrElse { return@withContext emptyList<Shelf>().toFeed() }
            return@withContext listOf<Shelf>(showShelf("podcast_url", "Podcast", listOf(show))).toFeed()
        }
        val found = runCatching { RssFeed.searchDirectory(text) }.getOrElse { emptyList() }
        val shelves = if (found.isEmpty()) emptyList()
        else listOf(Shelf.Lists.Items(
            id = "podcast_shows",
            title = "Podcast",
            list = found.map { showPlaylist(it) },
            subtitle = "Tap a show to see its episodes",
            type = Shelf.Lists.Type.Linear
        ))
        shelves.toFeed()
    }

    // ── Home / Library ─────────────────────────────────────────────────────────────

    private fun countryCode(): String {
        val raw = runCatching { settings?.getString("country") }.getOrNull().orEmpty().trim().lowercase()
        if (raw.length == 2) return raw
        val fromLocale = java.util.Locale.getDefault().country.orEmpty().lowercase()
        return if (fromLocale.length == 2) fromLocale else "us"
    }

    override suspend fun loadHomeFeed(): Feed<Shelf> = withContext(Dispatchers.IO) {
        val followed = followedShows()
        val shelves = ArrayList<Shelf>()
        if (followed.isNotEmpty()) shelves.add(showShelf("podcast_followed", "I tuoi podcast", followed))
        // Home must never be empty: when nothing is followed, show the Apple Podcasts top list.
        val popular = if (followed.size >= 6) emptyList()
        else runCatching { RssFeed.topShows(countryCode()) }.getOrElse { emptyList() }
        if (popular.isNotEmpty()) shelves.add(showShelf("podcast_popular", "Podcast popolari", popular))
        Feed(emptyList()) { shelves.toFeedData() }
    }

    override suspend fun loadLibraryFeed(): Feed<Shelf> = withContext(Dispatchers.IO) {
        val followed = followedShows()
        val shelves = if (followed.isEmpty()) emptyList()
        else listOf(showShelf("podcast_followed", "I tuoi podcast", followed))
        Feed(emptyList()) { shelves.toFeedData() }
    }

    // ── PlaylistClient: a show is a playlist ────────────────────────────────────────

    override suspend fun loadPlaylist(playlist: Playlist): Playlist = withContext(Dispatchers.IO) {
        val show = showOf(playlist)
        val (loaded, _) = runCatching { RssFeed.load(show.feedUrl) }.getOrElse { return@withContext playlist }
        val merged = loaded.copy(
            title = loaded.title.ifBlank { show.title },
            author = loaded.author.ifBlank { show.author },
            artwork = loaded.artwork.ifBlank { show.artwork },
            description = loaded.description.ifBlank { show.description }
        )
        showPlaylist(merged)
    }

    override suspend fun loadTracks(playlist: Playlist): Feed<Track> = withContext(Dispatchers.IO) {
        val show = showOf(playlist)
        val (loaded, episodes) = RssFeed.load(show.feedUrl)
        val tracks = episodes.map { episodeTrack(loaded, it) }
        Feed(emptyList()) {
            val data = tracks.toFeedData()
            data
        }
    }

    override suspend fun loadFeed(playlist: Playlist): Feed<Shelf>? = null

    // ── TrackClient: an episode is a track with the direct enclosure URL ────────────

    override suspend fun loadTrack(track: Track, isDownload: Boolean): Track {
        if (track.streamables.any { it.extras["url"]?.startsWith("http") == true }) return track
        val url = track.extras["enc"]?.takeIf { it.startsWith("http") }
            ?: throw IllegalStateException("Nalivy Podcast: episode audio URL is missing. Reload the show.")
        val streamable = Streamable.server(
            id = "podcast:" + RssFeed.sha1(url),
            quality = 30,
            title = "RSS",
            extras = mapOf("url" to url)
        )
        return track.copy(streamables = listOf(streamable))
    }

    override suspend fun loadStreamableMedia(streamable: Streamable, isDownload: Boolean): Streamable.Media {
        val url = streamable.extras["url"]?.trim().orEmpty()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw IllegalStateException("Nalivy Podcast: episode audio URL is missing")
        }
        val source = Streamable.Source.Http(
            request = url.toGetRequest(),
            type = Streamable.SourceType.Progressive,
            quality = 30,
            title = "RSS"
        )
        return source.toMedia()
    }

    override suspend fun loadFeed(track: Track): Feed<Shelf>? = null

    // ── FollowClient: follow a show without an account ──────────────────────────────

    override suspend fun isFollowing(item: EchoMediaItem): Boolean =
        item is Playlist && followedShows().any { RssFeed.showId(it.feedUrl) == item.id }

    override suspend fun followItem(item: EchoMediaItem, shouldFollow: Boolean) {
        if (item !is Playlist) return
        val current = followedShows().filterNot { RssFeed.showId(it.feedUrl) == item.id }.toMutableList()
        if (shouldFollow) {
            val show = shows[item.id] ?: RssFeed.showFromPlaylistId(item.id, item.extras) ?: Show(
                feedUrl = item.extras["feed"].orEmpty(),
                title = item.title,
                author = item.authors.firstOrNull()?.name.orEmpty(),
                artwork = "",
                description = ""
            )
            if (show.feedUrl.startsWith("http")) current.add(0, show)
        }
        saveFollowed(current)
    }

    override suspend fun getFollowersCount(item: EchoMediaItem): Long? = null
}
