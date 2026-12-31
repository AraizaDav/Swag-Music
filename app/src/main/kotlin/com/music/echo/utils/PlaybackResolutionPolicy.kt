package echo.music.iad1tya.utils

import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** Deterministic policy shared by the YouTube resolver and its unit tests. */
internal object PlaybackResolutionPolicy {
  const val REFUSAL_COOLDOWN_MS = 10 * 60 * 1000L
  const val URL_EXPIRY_SAFETY_MARGIN_MS = 60_000L
  val refusalCodes = setOf(403, 404, 410, 416)
  val clientSequence =
    listOf("VISIONOS", "ANDROID_VR_1_65_10", "WEB_REMIX", "WEB", "MWEB", "WEB_CREATOR", "TVHTML5", "IOS")

  enum class QualityTier(val maxKbps: Int) {
    HIGHEST(320),
    HIGH(160),
    LOW(64),
  }

  enum class FailureKind {
    TRANSIENT,
    LOGIN_REQUIRED,
    BOT_DETECTED,
    STREAM_INVALID,
  }

  data class FormatCandidate(
    val itag: Int,
    val bitrate: Int,
    val isWebm: Boolean,
  )

  fun qualityLadder(start: QualityTier = QualityTier.HIGHEST): List<QualityTier> =
    QualityTier.entries.dropWhile { it.ordinal < start.ordinal }

  fun canRunEmergencyResolvers(failure: FailureKind): Boolean =
    failure != FailureKind.LOGIN_REQUIRED && failure != FailureKind.BOT_DETECTED

  fun isRefusal(code: Int): Boolean = code in refusalCodes

  fun classifyPlayabilityFailure(
    status: String?,
    reason: String?,
    isBotDetected: Boolean,
  ): FailureKind {
    if (isBotDetected) return FailureKind.BOT_DETECTED
    val normalizedStatus = status.orEmpty().uppercase()
    val normalizedReason = reason.orEmpty().lowercase()
    return when {
      normalizedStatus == "LOGIN_REQUIRED" ||
        normalizedReason.contains("sign in") ||
        normalizedReason.contains("confirm your age") ||
        normalizedReason.contains("age-restricted") ||
        normalizedReason.contains("age restricted") -> FailureKind.LOGIN_REQUIRED
      else -> FailureKind.STREAM_INVALID
    }
  }

  /** Selects the best audio candidate matching [tier]'s bitrate ceiling without repeating [excludedItags]. */
  fun selectFormatForTier(
    candidates: List<FormatCandidate>,
    tier: QualityTier,
    forceOpus: Boolean,
    excludedItags: Set<Int> = emptySet(),
  ): FormatCandidate? {
    var pool = candidates.filterNot { it.itag in excludedItags }
    if (pool.isEmpty()) return null

    if (forceOpus) {
      val webmOnly = pool.filter { it.isWebm }
      if (webmOnly.isNotEmpty()) pool = webmOnly
    }

    // Allow modest VBR headroom above the nominal tier kbps (e.g., 160 kbps Opus peaking ~185 kbps).
    val ceilingBps =
      when (tier) {
        QualityTier.HIGHEST -> Int.MAX_VALUE
        QualityTier.HIGH -> 192_000
        QualityTier.LOW -> 84_000
      }

    val withinTier = pool.filter { it.bitrate <= ceilingBps }
    val selectionPool =
      if (withinTier.isNotEmpty()) {
        withinTier
      } else if (tier != QualityTier.HIGHEST) {
        // When descending to HIGH or LOW and no format is under ceiling, fall back to the lowest
        // remaining bitrate so we actually try a lighter stream instead of failing immediately.
        listOfNotNull(pool.minByOrNull { it.bitrate })
      } else {
        pool
      }

    return selectionPool.maxByOrNull {
      it.bitrate + (if (it.isWebm) 10_240 else 0)
    }
  }

  /** Extracts the `expire` Unix epoch seconds query parameter from a stream URL, if present. */
  fun extractStreamExpireEpochSeconds(url: String): Long? =
    runCatching {
      val rawQuery = URI(url).rawQuery ?: return@runCatching null
      rawQuery.split('&').firstNotNullOfOrNull { pair ->
        val idx = pair.indexOf('=')
        if (idx <= 0) return@firstNotNullOfOrNull null
        if (pair.substring(0, idx) == "expire") {
          pair.substring(idx + 1).toLongOrNull()
        } else {
          null
        }
      }
    }.getOrNull()

  /**
   * Computes the cache expiration timestamp in epoch millis using the real `expire=` query parameter
   * when present, bounded by [streamExpiresInSeconds], and minus [safetyMarginMs] when possible.
   */
  fun computeCacheExpiryMs(
    url: String,
    streamExpiresInSeconds: Int,
    nowMs: Long = System.currentTimeMillis(),
    safetyMarginMs: Long = URL_EXPIRY_SAFETY_MARGIN_MS,
  ): Long {
    val relativeExpiryMs = nowMs + streamExpiresInSeconds.coerceAtLeast(1) * 1000L
    val urlExpireSec = extractStreamExpireEpochSeconds(url) ?: return relativeExpiryMs
    val urlExpiryMs = urlExpireSec * 1000L
    val earliestMs = minOf(relativeExpiryMs, urlExpiryMs)
    val marginApplied = earliestMs - safetyMarginMs
    return if (marginApplied > nowMs) marginApplied else earliestMs
  }
}

/**
 * Remembers the successful first client per video and temporarily excludes clients that returned a
 * terminal HTTP refusal. Keys are profile identities (client name + version), not just client name.
 */
internal class YouTubeClientMemory(private val clockMs: () -> Long = System::currentTimeMillis) {
  private val lastSuccessfulClient = ConcurrentHashMap<String, String>()
  private val refusedUntil = ConcurrentHashMap<Pair<String, String>, Long>()

  fun order(videoId: String, configured: List<String>): List<String> {
    val now = clockMs()
    configured.forEach { client ->
      refusedUntil[videoId to client]?.takeIf { it <= now }?.let {
        refusedUntil.remove(videoId to client, it)
      }
    }
    val eligible = configured.filterNot { (refusedUntil[videoId to it] ?: 0L) > now }
    val lastSuccess = lastSuccessfulClient[videoId]
    return if (lastSuccess != null && lastSuccess in eligible) {
      listOf(lastSuccess) + eligible.filterNot { it == lastSuccess }
    } else {
      eligible
    }
  }

  fun lastSuccessful(videoId: String): String? = lastSuccessfulClient[videoId]

  fun recordSuccess(videoId: String, client: String) {
    lastSuccessfulClient[videoId] = client
    refusedUntil.remove(videoId to client)
  }

  fun recordHttpResult(videoId: String, client: String, code: Int) {
    if (PlaybackResolutionPolicy.isRefusal(code)) {
      refusedUntil[videoId to client] = clockMs() + PlaybackResolutionPolicy.REFUSAL_COOLDOWN_MS
      if (lastSuccessfulClient[videoId] == client) lastSuccessfulClient.remove(videoId, client)
    } else if (code in 200..299 || code == 405) {
      recordSuccess(videoId, client)
    }
  }

  fun isRefused(videoId: String, client: String): Boolean =
    (refusedUntil[videoId to client] ?: 0L) > clockMs()

  fun clearForVideo(videoId: String) {
    lastSuccessfulClient.remove(videoId)
    refusedUntil.keys.removeIf { it.first == videoId }
  }

  fun clearAll() {
    lastSuccessfulClient.clear()
    refusedUntil.clear()
  }
}

/**
 * Bounded, consume-once cache for the ~512 KB first chunk already read by stream validation so
 * [com.music.echo.playback.ChunkedDataSource] can serve bytes `0..<chunk.size` from memory instead
 * of downloading the opening chunk twice.
 */
internal class ValidatedChunkCache(
  private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
  private val ttlMs: Long = DEFAULT_TTL_MS,
  private val clockMs: () -> Long = System::currentTimeMillis,
) {
  private class Entry(val bytes: ByteArray, val expiresAtMs: Long)

  private val entries = LinkedHashMap<String, Entry>(maxEntries, 0.75f, true)

  @Synchronized
  fun put(url: String, bytes: ByteArray) {
    if (bytes.isEmpty()) return
    evictExpired(clockMs())
    entries[url] = Entry(bytes, clockMs() + ttlMs)
    while (entries.size > maxEntries) {
      val eldest = entries.entries.iterator()
      if (eldest.hasNext()) {
        eldest.next()
        eldest.remove()
      }
    }
  }

  @Synchronized
  fun consume(url: String): ByteArray? {
    val now = clockMs()
    evictExpired(now)
    val entry = entries.remove(url) ?: return null
    return entry.bytes.takeIf { entry.expiresAtMs > now }
  }

  @Synchronized
  fun remove(url: String) {
    entries.remove(url)
  }

  @Synchronized
  fun clear() {
    entries.clear()
  }

  private fun evictExpired(now: Long) {
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
      if (iterator.next().value.expiresAtMs <= now) iterator.remove()
    }
  }

  companion object {
    const val DEFAULT_MAX_ENTRIES = 6
    const val DEFAULT_TTL_MS = 60_000L
  }
}
