package echo.music.iad1tya.utils

import android.content.Context
import androidx.datastore.preferences.core.edit
import echo.music.iad1tya.constants.RecentHomeCollectionsKey
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

internal enum class RecentHomeCollectionType(val value: String) {
  ALBUM("album"),
  PLAYLIST("playlist");

  companion object {
    fun from(value: String): RecentHomeCollectionType? =
      entries.firstOrNull { it.value == value }
  }
}

internal data class RecentHomeCollectionRef(
  val type: RecentHomeCollectionType,
  val id: String,
  val title: String?,
  val thumbnail: String?,
)

internal fun decodeRecentHomeCollections(encoded: String?): List<RecentHomeCollectionRef> {
  if (encoded.isNullOrBlank()) return emptyList()
  return try {
    val json = JSONArray(encoded)
    (0 until json.length())
      .mapNotNull { index ->
        val item = json.optJSONObject(index) ?: return@mapNotNull null
        val type = RecentHomeCollectionType.from(item.optString("type")) ?: return@mapNotNull null
        val id = item.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        RecentHomeCollectionRef(
          type = type,
          id = id,
          title = item.stringOrNull("title"),
          thumbnail = item.stringOrNull("thumbnail"),
        )
      }
      .distinctBy { it.type to it.id }
  } catch (e: Exception) {
    Timber.tag("RecentHome").w(e, "Could not read recent Home collections")
    emptyList()
  }
}

private fun JSONObject.stringOrNull(name: String): String? =
  if (!has(name) || isNull(name)) null else optString(name).takeIf(String::isNotBlank)

internal suspend fun Context.recordRecentHomeCollection(
  type: RecentHomeCollectionType,
  id: String,
  title: String? = null,
  thumbnail: String? = null,
) {
  if (id.isBlank()) return
  dataStore.edit { preferences ->
    val existing =
      decodeRecentHomeCollections(preferences[RecentHomeCollectionsKey])
        .firstOrNull { it.type == type && it.id == id }
    val updated =
      (listOf(
        RecentHomeCollectionRef(
          type = type,
          id = id,
          title = title ?: existing?.title,
          thumbnail = thumbnail ?: existing?.thumbnail,
        ),
      ) +
          decodeRecentHomeCollections(preferences[RecentHomeCollectionsKey])
            .filterNot { it.type == type && it.id == id })
        .take(32)
    preferences[RecentHomeCollectionsKey] =
      JSONArray().apply {
        updated.forEach { item ->
            put(
              JSONObject()
                .put("type", item.type.value)
                .put("id", item.id)
                .put("title", item.title ?: JSONObject.NULL)
                .put("thumbnail", item.thumbnail ?: JSONObject.NULL),
            )
        }
      }.toString()
  }
}
