# Nalivy Podcast (Echo extension)

RSS podcasts for Echo Player. Extension id `nalivy_podcast`: it lives next to Nalivy Core.
No login, no API key.

- **Search**: type a show name; shows come from the iTunes Search directory (only to find the feed URL).
- **Feed URL**: paste an `https://...` RSS/Atom feed URL in search to open that show directly.
- **Show**: an Echo Playlist. **Episode**: an Echo Track. Audio is the publisher enclosure URL, played directly.
- **Follow**: follow a show without an account; followed shows appear in Home and Library.
- **Missing**: Echo has no podcast screen. There is no played/unplayed state and no resume point per episode.

## Build

Requirements: JDK 17, Android SDK (platform 36).

```
./gradlew :ext:test
./gradlew :app:assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`; rename it `NalivyPodcast-v1.0.0.eapk` to install it in Echo.

## Roadmap

- YTM podcast show/episode metadata (YTM episodes resolved by Nalivy Core `ytmusic:episode` support).

## Home (v1.1.1)

- Covers HD: 600x600 (artworkUrl600 or 100x100 URL changed to 600x600) for popular shows and search results.
- Icon: whale with headphones on a black background.

## Home (v1.1.0)

- Home and Library never stay empty: followed shows are listed first ("I tuoi podcast"), then the Apple Podcasts top list for your country ("Podcast popolari", 24 h cache, no account).
