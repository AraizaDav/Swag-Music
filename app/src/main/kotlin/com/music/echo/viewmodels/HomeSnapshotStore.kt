package echo.music.iad1tya.viewmodels

import android.content.Context
import com.music.innertube.models.Album
import com.music.innertube.models.AlbumItem
import com.music.innertube.models.Artist
import com.music.innertube.models.ArtistItem
import com.music.innertube.models.BrowseEndpoint
import com.music.innertube.models.PlaylistItem
import com.music.innertube.models.SongItem
import com.music.innertube.models.YTItem
import com.music.innertube.pages.ExplorePage
import com.music.innertube.pages.HomePage
import com.music.innertube.pages.MoodAndGenres
import echo.music.iad1tya.db.entities.LocalItem
import echo.music.iad1tya.models.SimilarRecommendation
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

internal data class CachedDailyDiscover(val seedId: String, val recommendation: YTItem)

internal data class CachedSimilarRecommendation(
  val titleType: String,
  val titleId: String,
  val items: List<YTItem>,
)

internal data class CachedCommunityPlaylist(
  val playlist: PlaylistItem,
  val songs: List<SongItem>,
)

internal data class HomeSnapshot(
  val homePage: HomePage,
  val dailyDiscover: List<CachedDailyDiscover>,
  val similarRecommendations: List<CachedSimilarRecommendation>?,
  val accountPlaylists: List<PlaylistItem>?,
  val communityPlaylists: List<CachedCommunityPlaylist>?,
  val explorePage: ExplorePage?,
)

internal class HomeSnapshotStore(context: Context) {
  private val file = File(context.filesDir, FILE_NAME)

  fun load(accountKey: String): HomeSnapshot? =
    try {
      if (!file.exists()) return null
      val root = JSONObject(file.readText())
      if (root.optInt("version") != VERSION || root.optString("account") != accountKey) {
        return null
      }

      HomeSnapshot(
        homePage =
          HomePage(
            chips =
              root.optJSONArray("chips")?.let { chips ->
                (0 until chips.length()).mapNotNull { readChip(chips.getJSONObject(it)) }
              },
            sections =
              root.getJSONArray("sections").let { sections ->
                (0 until sections.length()).mapNotNull {
                  readSection(sections.getJSONObject(it))
                }
              },
          ),
        dailyDiscover =
          root.optJSONArray("dailyDiscover")?.let { items ->
            (0 until items.length()).mapNotNull { readDailyDiscover(items.getJSONObject(it)) }
          }.orEmpty(),
        similarRecommendations =
          root.optJSONArrayOrNull("similarRecommendations")?.let { items ->
            (0 until items.length()).mapNotNull {
              readSimilarRecommendation(items.getJSONObject(it))
            }
          },
        accountPlaylists =
          root.optJSONArrayOrNull("accountPlaylists")?.let { items ->
            (0 until items.length()).mapNotNull { readItem(items.getJSONObject(it)) as? PlaylistItem }
          },
        communityPlaylists =
          root.optJSONArrayOrNull("communityPlaylists")?.let { items ->
            (0 until items.length()).mapNotNull {
              readCommunityPlaylist(items.getJSONObject(it))
            }
          },
        explorePage =
          root.optJSONObject("explorePage")?.let { explore ->
            ExplorePage(
              newReleaseAlbums =
                explore.getJSONArray("newReleaseAlbums").let { albums ->
                  (0 until albums.length()).mapNotNull {
                    readItem(albums.getJSONObject(it)) as? AlbumItem
                  }
                },
              moodAndGenres =
                explore.getJSONArray("moodAndGenres").let { genres ->
                  (0 until genres.length()).mapNotNull { readMoodAndGenre(genres.getJSONObject(it)) }
                },
            )
          },
      )
    } catch (e: Exception) {
      Timber.tag(TAG).w(e, "Could not read Home snapshot")
      null
    }

  fun save(
    accountKey: String,
    homePage: HomePage,
    dailyDiscover: List<DailyDiscoverItem>?,
    similarRecommendations: List<SimilarRecommendation>?,
    accountPlaylists: List<PlaylistItem>?,
    communityPlaylists: List<CommunityPlaylistItem>?,
    explorePage: ExplorePage?,
  ) {
    try {
      val root =
        JSONObject()
          .put("version", VERSION)
          .put("account", accountKey)
          .put(
            "chips",
            homePage.chips?.let { chips -> JSONArray().apply { chips.forEach { put(writeChip(it)) } } }
              ?: JSONObject.NULL,
          )
          .put(
            "sections",
            JSONArray().apply { homePage.sections.forEach { put(writeSection(it)) } },
          )
          .put(
            "dailyDiscover",
            JSONArray().apply {
              dailyDiscover.orEmpty().forEach { item ->
                put(
                  JSONObject()
                    .put("seedId", item.seed.id)
                    .put("recommendation", writeItem(item.recommendation)),
                )
              }
            },
          )
          .put(
            "similarRecommendations",
            similarRecommendations
              ?.let { items ->
                JSONArray().apply {
                  items.forEach { item ->
                    val titleTypeAndId = item.title.cacheIdentity() ?: return@forEach
                    put(
                      JSONObject()
                        .put("titleType", titleTypeAndId.first)
                        .put("titleId", titleTypeAndId.second)
                        .put("items", writeItems(item.items)),
                    )
                  }
                }
              }
              ?: JSONObject.NULL,
          )
          .put(
            "accountPlaylists",
            accountPlaylists?.let(::writeItems) ?: JSONObject.NULL,
          )
          .put(
            "communityPlaylists",
            communityPlaylists
              ?.let { items ->
                JSONArray().apply {
                  items.forEach { item ->
                    put(
                      JSONObject()
                        .put("playlist", writeItem(item.playlist))
                        .put("songs", writeItems(item.songs)),
                    )
                  }
                }
              }
              ?: JSONObject.NULL,
          )
          .put(
            "explorePage",
            explorePage?.let { explore ->
              JSONObject()
                .put("newReleaseAlbums", writeItems(explore.newReleaseAlbums))
                .put(
                  "moodAndGenres",
                  JSONArray().apply {
                    explore.moodAndGenres.forEach {
                      put(
                        JSONObject()
                          .put("title", it.title)
                          .put("stripeColor", it.stripeColor)
                          .put("endpoint", writeEndpoint(it.endpoint)),
                      )
                    }
                  },
                )
            }
              ?: JSONObject.NULL,
          )

      val temporaryFile = File(file.parentFile, "$FILE_NAME.tmp")
      temporaryFile.writeText(root.toString())
      if (!temporaryFile.renameTo(file)) {
        temporaryFile.delete()
        Timber.tag(TAG).w("Could not replace Home snapshot file")
      }
    } catch (e: Exception) {
      Timber.tag(TAG).w(e, "Could not save Home snapshot")
    }
  }

  private fun writeSection(section: HomePage.Section) =
    JSONObject()
      .put("title", section.title)
      .put("label", section.label ?: JSONObject.NULL)
      .put("thumbnail", section.thumbnail ?: JSONObject.NULL)
      .put("endpoint", section.endpoint?.let(::writeEndpoint) ?: JSONObject.NULL)
      .put("items", writeItems(section.items))
      .put(
        "shuffle",
        section.shuffle?.let {
          JSONObject().put("title", it.title).put("thumbnail", it.thumbnail ?: JSONObject.NULL)
        }
          ?: JSONObject.NULL,
      )
      .put("liveOnly", section.liveOnly)

  private fun readSection(json: JSONObject): HomePage.Section? {
    val title = json.optStringOrNull("title") ?: return null
    val items =
      json.optJSONArray("items")?.let { array ->
        (0 until array.length()).mapNotNull { readItem(array.getJSONObject(it)) }
      } ?: return null
    if (items.isEmpty()) return null
    val shuffle =
      json.optJSONObject("shuffle")?.let {
        HomePage.Section.Shuffle(
          title = it.optStringOrNull("title") ?: return@let null,
          thumbnail = it.optStringOrNull("thumbnail"),
        )
      }
    return HomePage.Section(
      title = title,
      label = json.optStringOrNull("label"),
      thumbnail = json.optStringOrNull("thumbnail"),
      endpoint = json.optJSONObject("endpoint")?.let(::readEndpoint),
      items = items,
      shuffle = shuffle,
      liveOnly = json.optBoolean("liveOnly", false),
    )
  }

  private fun writeChip(chip: HomePage.Chip) =
    JSONObject()
      .put("title", chip.title)
      .put("endpoint", chip.endpoint?.let(::writeEndpoint) ?: JSONObject.NULL)
      .put("deselectEndPoint", chip.deselectEndPoint?.let(::writeEndpoint) ?: JSONObject.NULL)

  private fun readChip(json: JSONObject): HomePage.Chip? {
    val title = json.optStringOrNull("title") ?: return null
    return HomePage.Chip(
      title = title,
      endpoint = json.optJSONObject("endpoint")?.let(::readEndpoint),
      deselectEndPoint = json.optJSONObject("deselectEndPoint")?.let(::readEndpoint),
    )
  }

  private fun writeEndpoint(endpoint: BrowseEndpoint) =
    JSONObject()
      .put("browseId", endpoint.browseId)
      .put("params", endpoint.params ?: JSONObject.NULL)

  private fun readEndpoint(json: JSONObject): BrowseEndpoint? {
    val browseId = json.optStringOrNull("browseId") ?: return null
    return BrowseEndpoint(browseId = browseId, params = json.optStringOrNull("params"))
  }

  private fun writeItems(items: List<YTItem>) =
    JSONArray().apply { items.mapNotNull(::writeItem).forEach(::put) }

  private fun writeItem(item: YTItem): JSONObject? =
    when (item) {
      is SongItem ->
        JSONObject()
          .put("type", "song")
          .put("id", item.id)
          .put("title", item.title)
          .put("artists", JSONArray().apply { item.artists.forEach { put(writeArtist(it)) } })
          .put(
            "album",
            item.album?.let { JSONObject().put("name", it.name).put("id", it.id) }
              ?: JSONObject.NULL,
          )
          .put("duration", item.duration ?: JSONObject.NULL)
          .put("musicVideoType", item.musicVideoType ?: JSONObject.NULL)
          .put("thumbnail", item.thumbnail)
          .put("explicit", item.explicit)
          .put("setVideoId", item.setVideoId ?: JSONObject.NULL)
      is AlbumItem ->
        JSONObject()
          .put("type", "album")
          .put("browseId", item.browseId)
          .put("playlistId", item.playlistId)
          .put("id", item.id)
          .put("title", item.title)
          .put("artists", item.artists?.let(::writeArtists) ?: JSONObject.NULL)
          .put("year", item.year ?: JSONObject.NULL)
          .put("thumbnail", item.thumbnail)
          .put("explicit", item.explicit)
          .put("description", item.description ?: JSONObject.NULL)
      is ArtistItem ->
        JSONObject()
          .put("type", "artist")
          .put("id", item.id)
          .put("title", item.title)
          .put("thumbnail", item.thumbnail ?: JSONObject.NULL)
          .put("channelId", item.channelId ?: JSONObject.NULL)
      is PlaylistItem ->
        JSONObject()
          .put("type", "playlist")
          .put("id", item.id)
          .put("title", item.title)
          .put("author", item.author?.let(::writeArtist) ?: JSONObject.NULL)
          .put("songCountText", item.songCountText ?: JSONObject.NULL)
          .put("thumbnail", item.thumbnail ?: JSONObject.NULL)
          .put("isEditable", item.isEditable)
          .put("isPodcast", item.isPodcast)
    }

  private fun readItem(json: JSONObject): YTItem? =
    when (json.optString("type")) {
      "song" -> {
        val id = json.optStringOrNull("id") ?: return null
        val title = json.optStringOrNull("title") ?: return null
        val thumbnail = json.optStringOrNull("thumbnail") ?: return null
        SongItem(
          id = id,
          title = title,
          artists =
            json.optJSONArray("artists")?.let { readArtists(it) }.orEmpty(),
          album =
            json.optJSONObject("album")?.let {
              Album(
                name = it.optStringOrNull("name") ?: return@let null,
                id = it.optStringOrNull("id") ?: return@let null,
              )
            },
          duration = json.optIntOrNull("duration"),
          musicVideoType = json.optStringOrNull("musicVideoType"),
          thumbnail = thumbnail,
          explicit = json.optBoolean("explicit", false),
          setVideoId = json.optStringOrNull("setVideoId"),
        )
      }
      "album" -> {
        val browseId = json.optStringOrNull("browseId") ?: return null
        val title = json.optStringOrNull("title") ?: return null
        val thumbnail = json.optStringOrNull("thumbnail") ?: return null
        AlbumItem(
          browseId = browseId,
          playlistId = json.optStringOrNull("playlistId") ?: browseId,
          id = json.optStringOrNull("id") ?: browseId,
          title = title,
          artists = json.optJSONArray("artists")?.let(::readArtists),
          year = json.optIntOrNull("year"),
          thumbnail = thumbnail,
          explicit = json.optBoolean("explicit", false),
          description = json.optStringOrNull("description"),
        )
      }
      "artist" -> {
        val id = json.optStringOrNull("id") ?: return null
        val title = json.optStringOrNull("title") ?: return null
        ArtistItem(
          id = id,
          title = title,
          thumbnail = json.optStringOrNull("thumbnail"),
          channelId = json.optStringOrNull("channelId"),
          shuffleEndpoint = null,
          radioEndpoint = null,
        )
      }
      "playlist" -> {
        val id = json.optStringOrNull("id") ?: return null
        val title = json.optStringOrNull("title") ?: return null
        PlaylistItem(
          id = id,
          title = title,
          author = json.optJSONObject("author")?.let(::readArtist),
          songCountText = json.optStringOrNull("songCountText"),
          thumbnail = json.optStringOrNull("thumbnail"),
          playEndpoint = null,
          shuffleEndpoint = null,
          radioEndpoint = null,
          isEditable = json.optBoolean("isEditable", false),
          isPodcast = json.optBoolean("isPodcast", false),
        )
      }
      else -> null
    }

  private fun writeArtists(artists: List<Artist>) =
    JSONArray().apply { artists.forEach { put(writeArtist(it)) } }

  private fun readArtists(json: JSONArray): List<Artist> =
    (0 until json.length()).mapNotNull { index -> readArtist(json.optJSONObject(index)) }

  private fun writeArtist(artist: Artist) =
    JSONObject()
      .put("name", artist.name)
      .put("id", artist.id ?: JSONObject.NULL)

  private fun readArtist(json: JSONObject?): Artist? {
    json ?: return null
    val name = json.optStringOrNull("name") ?: return null
    return Artist(name = name, id = json.optStringOrNull("id"))
  }

  private fun readDailyDiscover(json: JSONObject): CachedDailyDiscover? {
    val seedId = json.optStringOrNull("seedId") ?: return null
    val recommendation = json.optJSONObject("recommendation")?.let(::readItem) ?: return null
    return CachedDailyDiscover(seedId, recommendation)
  }

  private fun readSimilarRecommendation(json: JSONObject): CachedSimilarRecommendation? {
    val titleType = json.optStringOrNull("titleType") ?: return null
    val titleId = json.optStringOrNull("titleId") ?: return null
    val items =
      json.optJSONArray("items")?.let { array ->
        (0 until array.length()).mapNotNull { readItem(array.getJSONObject(it)) }
      } ?: return null
    return CachedSimilarRecommendation(titleType, titleId, items)
  }

  private fun readCommunityPlaylist(json: JSONObject): CachedCommunityPlaylist? {
    val playlist = json.optJSONObject("playlist")?.let(::readItem) as? PlaylistItem ?: return null
    val songs =
      json.optJSONArray("songs")?.let(::readItems)?.filterIsInstance<SongItem>().orEmpty()
    return CachedCommunityPlaylist(playlist, songs)
  }

  private fun readItems(json: JSONArray): List<YTItem> =
    (0 until json.length()).mapNotNull { readItem(json.getJSONObject(it)) }

  private fun readMoodAndGenre(json: JSONObject): MoodAndGenres.Item? {
    val title = json.optStringOrNull("title") ?: return null
    val endpoint = json.optJSONObject("endpoint")?.let(::readEndpoint) ?: return null
    return MoodAndGenres.Item(
      title = title,
      stripeColor = json.optLong("stripeColor"),
      endpoint = endpoint,
    )
  }

  private fun LocalItem.cacheIdentity(): Pair<String, String>? =
    when (this) {
      is echo.music.iad1tya.db.entities.Song -> "song" to id
      is echo.music.iad1tya.db.entities.Album -> "album" to id
      is echo.music.iad1tya.db.entities.Artist -> "artist" to id
      is echo.music.iad1tya.db.entities.Playlist -> "playlist" to id
    }

  private fun JSONObject.optJSONArrayOrNull(name: String): JSONArray? =
    if (!has(name) || isNull(name)) null else optJSONArray(name)

  private fun JSONObject.optStringOrNull(name: String): String? =
    if (!has(name) || isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

  private fun JSONObject.optIntOrNull(name: String): Int? =
    if (!has(name) || isNull(name)) null else optInt(name)

  private companion object {
    const val TAG = "HomeSnapshot"
    const val FILE_NAME = "home_snapshot.json"
    const val VERSION = 1
  }
}
