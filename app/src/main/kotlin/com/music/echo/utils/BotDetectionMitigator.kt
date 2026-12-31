package echo.music.iad1tya.utils

import androidx.datastore.preferences.core.edit
import com.music.innertube.YouTube
import echo.music.iad1tya.constants.VisitorDataKey
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

object BotDetectionMitigator {
  private const val TAG = "BotDetectionMitigator"

  private val failureCount = AtomicInteger(0)

  private val GEO_ERROR_SIGNATURES =
    listOf(
      "not available in your country",
      "not available in your region",
      "not available in this country",
      "not available in this region",
      "geo-restricted",
      "GEO_RESTRICTED",
      "NOT_AVAILABLE_IN_THIS_COUNTRY",
      "only available in certain countries",
      "country restriction",
      "region restriction",
    )

  private val BOT_ERROR_SIGNATURES =
    listOf(
      "sign in to confirm you're not a bot",
      "sign in to confirm you\u2019re not a bot",
      "confirm you're not a bot",
      "confirm you\u2019re not a bot",
      "automated queries",
      "error 2000",
      "403",
      "this content isn't available on this device",
    )

  private val AGE_OR_LOGIN_SIGNATURES =
    listOf(
      "confirm your age",
      "age-restricted",
      "age restricted",
    )

  fun notifyPlaybackFailure(isLoggedIn: Boolean, errorMessage: String? = null): Boolean {
    if (isLoggedIn) return false
    if (isGeoError(errorMessage)) return false

    failureCount.incrementAndGet()
    return true
  }

  fun notifyPlaybackSuccess() {
    failureCount.set(0)
  }

  suspend fun rotateGuestSession() {
    rotateSessionTokens(isLoggedIn = false)
  }

  /**
   * Refreshes session identity after YouTube flags requests as automated: clears stale guest
   * `dataSyncId` when unauthenticated, drops and re-fetches `visitorData`, and resets failure count.
   */
  suspend fun rotateSessionTokens(isLoggedIn: Boolean) {
    Timber.tag(TAG).i("Rotating YouTube session tokens (isLoggedIn=$isLoggedIn)...")
    PlaybackLogManager.log(
      PlaybackLogLevel.BOT,
      "Rotating session tokens",
      "Refreshing visitorData after bot detection (isLoggedIn=$isLoggedIn)",
    )

    withContext(Dispatchers.IO) {
      val currentLocale = YouTube.locale

      if (!isLoggedIn) {
        YouTube.clearGuestSession()
      } else {
        YouTube.visitorData = null
      }

      YouTube.refreshVisitorData()
        .onSuccess { newData ->
          Timber.tag(TAG).i("New visitorData obtained for region ${currentLocale.gl} (len=${newData.length}).")

          AppContextHolder.appContext.dataStore.edit { settings ->
            settings[VisitorDataKey] = newData
          }
        }
        .onFailure { e ->
          Timber.tag(TAG).e(e, "Failed to refresh visitorData during rotation")

          YouTube.locale = currentLocale
        }
    }

    failureCount.set(0)
  }

  fun isGeoError(message: String?): Boolean {
    if (message == null) return false
    val lower = message.lowercase()
    return GEO_ERROR_SIGNATURES.any { lower.contains(it.lowercase()) }
  }

  fun isBotDetectionError(message: String?): Boolean {
    if (message == null) return false
    val lower = message.lowercase()
    val hasBotMarker = BOT_ERROR_SIGNATURES.any { lower.contains(it) }
    if (!hasBotMarker) return false
    val hasExplicitBotPrompt =
      lower.contains("not a bot") || lower.contains("automated queries")
    if (!hasExplicitBotPrompt && AGE_OR_LOGIN_SIGNATURES.any { lower.contains(it) }) {
      return false
    }
    return true
  }

  fun reset() {
    failureCount.set(0)
  }
}
