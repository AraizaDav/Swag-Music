/** Metrolist Project (C) 2026 Licensed under GPL-3.0 | See git history for contributors */
package echo.music.iad1tya.utils

import android.net.ConnectivityManager
import android.net.Uri
import com.music.innertube.NewPipeExtractor
import com.music.innertube.YouTube
import com.music.innertube.models.YouTubeClient
import com.music.innertube.models.YouTubeClient.Companion.ANDROID_VR_1_43_32
import com.music.innertube.models.YouTubeClient.Companion.ANDROID_VR_1_65_10
import com.music.innertube.models.YouTubeClient.Companion.IOS
import com.music.innertube.models.YouTubeClient.Companion.MWEB
import com.music.innertube.models.YouTubeClient.Companion.IPADOS
import com.music.innertube.models.YouTubeClient.Companion.MOBILE
import com.music.innertube.models.YouTubeClient.Companion.TVHTML5
import com.music.innertube.models.YouTubeClient.Companion.VISIONOS
import com.music.innertube.models.YouTubeClient.Companion.WEB
import com.music.innertube.models.YouTubeClient.Companion.WEB_CREATOR
import com.music.innertube.models.YouTubeClient.Companion.WEB_REMIX
import com.music.innertube.models.response.PlayerResponse
import echo.music.iad1tya.constants.AudioQuality
import echo.music.iad1tya.utils.YTPlayerUtils.MAIN_CLIENT
import echo.music.iad1tya.utils.YTPlayerUtils.STREAM_FALLBACK_CLIENTS
import echo.music.iad1tya.utils.YTPlayerUtils.validateStatus
import echo.music.iad1tya.utils.cipher.CipherDeobfuscator
import echo.music.iad1tya.utils.cipher.PlayerJsFetcher
import echo.music.iad1tya.utils.potoken.PoTokenGenerator
import echo.music.iad1tya.utils.potoken.PoTokenResult
import io.ktor.client.plugins.ResponseException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import timber.log.Timber

object YTPlayerUtils {
  private val extractionMutex = Mutex()
  private const val logTag = "YTPlayerUtils"
  private const val TAG = "YTPlayerUtils"

  /**
   * Which stream resolution engine to prefer.
   * - POTOKEN: Use Meld's PoToken + CipherDeobfuscator (default, most reliable)
   * - BRAVEPIPE: Use NewPipeExtractor (BravePipe) as primary
   * - AUTO: Try PoToken first, fall back to BravePipe automatically
   */
  @Volatile var forceOpusEnabled: Boolean = false

  @Volatile
  var playbackEngine: echo.music.iad1tya.constants.PlaybackEngine =
    echo.music.iad1tya.constants.PlaybackEngine.AUTO

  private val httpClient =
    OkHttpClient.Builder()
      .proxy(YouTube.proxy)
      .connectTimeout(12, TimeUnit.SECONDS)
      .readTimeout(12, TimeUnit.SECONDS)
      .writeTimeout(12, TimeUnit.SECONDS)
      .callTimeout(10, TimeUnit.SECONDS)
      .retryOnConnectionFailure(true)
      .build()

  private val poTokenGenerator = PoTokenGenerator()
  private val clientMemory = YouTubeClientMemory()
  private val resolvedUrlClients = ConcurrentHashMap<String, Pair<String, String>>()

  private data class CachedPlayback(
    val data: PlaybackData,
    val expiresAtMs: Long,
  )

  private val streamCache = ConcurrentHashMap<String, CachedPlayback>()

  @Volatile private var cachedStsValue: Int? = null
  @Volatile private var cachedStsAtMs: Long = 0L

  private fun clientKey(client: YouTubeClient): String =
    "${client.clientName}_${client.clientVersion}"

  private const val RESOLVER_STEP_TIMEOUT_MS = 12_000L
  private const val STS_CACHE_TTL_MS = 30 * 60 * 1000L
  private const val MAX_STREAM_CACHE_ENTRIES = 200

  fun initialize() {
    poTokenGenerator.initialize()
  }

  /**
   * Size of the first media chunk ExoPlayer requests. Must stay in sync with
   * `MusicService.CHUNK_LENGTH`; kept as a local copy so this object does not have to depend on the
   * playback service. Used by [validateStatus] so the probe and the real request match.
   */
  private const val VALIDATION_CHUNK_LENGTH = 512 * 1024L

  /**
   * Compact, redacted description of a googlevideo stream URL, for logging.
   *
   * User-supplied logcats for the 403 / IO_UNSPECIFIED reports contained **no stream URL at all** —
   * zero occurrences of `googlevideo`, `expire=`, `itag=` or `pot=` across 32k lines — so every
   * conclusion had to be inferred from mime and bitrate. These are the parameters that actually
   * decide whether the CDN serves the stream. Signature material (`sig`, `signature`, `sparams`) is
   * never printed, and `pot`/`n` are reduced to presence and length.
   */
  private fun describeStreamUrl(url: String): String =
    try {
      val uri = Uri.parse(url)
      val expire = uri.getQueryParameter("expire")?.toLongOrNull()
      val nowSec = System.currentTimeMillis() / 1000
      buildString {
        append("host=").append(uri.host ?: "?")
        append(" itag=").append(uri.getQueryParameter("itag") ?: "-")
        append(" mime=").append(uri.getQueryParameter("mime") ?: "-")
        append(" c=").append(uri.getQueryParameter("c") ?: "-")
        append(" expire=").append(expire ?: "-")
        if (expire != null) append("(in ").append(expire - nowSec).append("s)")
        append(" hasPot=").append(uri.getQueryParameter("pot") != null)
        append(" nLen=").append(uri.getQueryParameter("n")?.length ?: -1)
        append(" cpn=").append(uri.getQueryParameter("cpn") ?: "-")
        append(" lmt=").append(uri.getQueryParameter("lmt") ?: "-")
        append(" sabr=").append(uri.getQueryParameter("sabr") ?: "-")
        append(" clen=").append(uri.getQueryParameter("clen") ?: "-")
      }
    } catch (e: Exception) {
      "unparseable url (${e.javaClass.simpleName})"
    }

  /**
   * Everything about a `/player` response that decides whether it can produce a playable stream.
   *
   * `urls`/`ciphers`/`bare` is the key triple: a format carrying neither a `url` nor a
   * `signatureCipher` means YouTube served a **SABR-only** response for that client, which this app
   * cannot use at all. Distinguishing that from "no suitable format" and from "playability not OK"
   * is the difference between three completely different bugs.
   */
  private fun describeResponse(client: YouTubeClient, response: PlayerResponse?): String =
    try {
      if (response == null) {
        Fix403.kv("client" to client.clientName, "response" to "NULL(requestFailed)")
      } else {
        val adaptive = response.streamingData?.adaptiveFormats.orEmpty()
        val audio = adaptive.filter { it.isAudio }
        Fix403.kv(
          "client" to client.clientName,
          "clientVersion" to client.clientVersion,
          "status" to response.playabilityStatus.status,
          "reason" to response.playabilityStatus.reason,
          "hasStreamingData" to (response.streamingData != null),
          "expiresInSeconds" to response.streamingData?.expiresInSeconds,
          "adaptiveFormats" to adaptive.size,
          "audioFormats" to audio.size,
          "urls" to adaptive.count { !it.url.isNullOrEmpty() },
          "ciphers" to
            adaptive.count { !it.signatureCipher.isNullOrEmpty() || !it.cipher.isNullOrEmpty() },
          // Neither url nor cipher => SABR-only response, unusable by this app.
          "bare" to
            adaptive.count {
              it.url.isNullOrEmpty() &&
                it.signatureCipher.isNullOrEmpty() &&
                it.cipher.isNullOrEmpty()
            },
          "audioItags" to audio.joinToString("/") { it.itag.toString() }.ifEmpty { "-" },
          "musicVideoType" to response.videoDetails?.musicVideoType,
          "title" to response.videoDetails?.title,
        )
      }
    } catch (e: Exception) {
      "describeResponse failed (${e.javaClass.simpleName}: ${e.message})"
    }

  private val MAIN_CLIENT: YouTubeClient = WEB_REMIX

  /**
   * Ordered by *measured* ability to serve a whole file, not by theory.
   *
   * The decisive measurement: an IOS/IPADOS/ANDROID_VR(old) stream URL is a **~1 MiB preview**.
   * googlevideo serves a fixed byte prefix and answers 403 to everything past it — an offset-based
   * cap, binary-searched to the byte and stable across independent resolves:
   * ```
   * videoId       itag 251 last readable byte   = seconds of audio
   * Rr1Cdli5nE8   1040807                         ~61 of 268
   * phLb_SoPBlA   1049091                         ~61 of 274
   * UbX5Yns8fHk   1019638                         ~67 of 159
   * ```
   *
   * It is not request-count, not rate, not expiry: a fresh URL asked for `bytes=524288-1048575` as
   * its *first* request already 403s, and a range straddling the cap is rejected wholesale. Adding
   * `cpn`/`rn`, the client's own User-Agent, Origin/Referer, `alr`, `ratebypass` or a bogus `pot`
   * changes nothing. This is what produced the field reports of playback dying after 30-90 seconds
   * — ExoPlayer reads ahead, so the 403 lands before the audible stall.
   *
   * VISIONOS is the exception and the reason it now leads: probed on the same three videoIds it
   * read every file start to finish (2.4 / 4.5 / 4.7 MB, 100% 206), survived 51 ranged reads paced
   * over 300 s, and returned 206 for the exact byte offsets that 403 in production.
   *
   * IOS/IPADOS are kept at the tail deliberately — upstream deleted them, but a 1 MiB preview still
   * beats no stream at all if everything above fails. They must never be reached while a client
   * above them can serve the file.
   */
  private val STREAM_FALLBACK_CLIENTS: Array<YouTubeClient> =
    arrayOf(
      VISIONOS,
      ANDROID_VR_1_65_10,
      WEB_REMIX,
      WEB,
      MWEB,
      // Authenticated clients are attempted before public fallbacks when the user is signed in.
      WEB_CREATOR,
      TVHTML5,
      IOS,
      IPADOS,
    )
  // TVHTML5_SIMPLY_EMBEDDED_PLAYER was here as the login-free age-restriction bypass. It is dead
  // server-side: measured on device across four consecutive cascades and again in isolated probes,
  // it answers `ERROR / "YouTube is no longer supported in this application or device"` every
  // time, with zero formats. Keeping it cost a round trip (~70 ms) on every resolution that had
  // to pass through it and could never succeed. The definition is left in YouTubeClient.

  /**
   * For normal content we skip the MAIN_CLIENT (WEB_REMIX) stream attempt and start at the top of
   * [STREAM_FALLBACK_CLIENTS]. WEB_REMIX returns formats behind YouTube's signature cipher /
   * n-challenge, which can no longer be solved client-side; that attempt lives at `clientIndex ==
   * -1`, not inside the array, so skipping it means starting at index 0. Metadata/history still
   * come from the WEB_REMIX response fetched above.
   *
   * This used to be `indexOf(ANDROID_VR_1_43_32)`, which was index 2 under the old ordering. Under
   * the current ordering that expression resolves to **4**, silently skipping VISIONOS, ANDROID_VR
   * 1.65.10 and both TVHTML5 entries on every normal-content playback — i.e. it would have quietly
   * disabled the entire fix. Pinned to 0 and covered by a unit test.
   */
  private val NORMAL_CONTENT_STREAM_START_INDEX: Int = 0

  /**
   * Privately-owned (uploaded) tracks need TVHTML5. Resolved by identity rather than by a hardcoded
   * index, which under the previous ordering happened to be 1 and would now point at
   * [ANDROID_VR_1_65_10].
   */
  private val PRIVATE_TRACK_STREAM_START_INDEX: Int =
    STREAM_FALLBACK_CLIENTS.indexOf(TVHTML5).takeIf { it >= 0 } ?: 0

  data class PlaybackData(
    val audioConfig: PlayerResponse.PlayerConfig.AudioConfig?,
    val videoDetails: PlayerResponse.VideoDetails?,
    val playbackTracking: PlayerResponse.PlaybackTracking?,
    val format: PlayerResponse.StreamingData.Format,
    val streamUrl: String,
    val streamExpiresInSeconds: Int,
    val headers: Map<String, String>? = null,
  )

  /**
   * Custom player response intended to use for playback. Metadata like audioConfig and videoDetails
   * are from [MAIN_CLIENT]. Format & stream can be from [MAIN_CLIENT] or [STREAM_FALLBACK_CLIENTS].
   */
  suspend fun playerResponseForPlayback(
    videoId: String,
    playlistId: String? = null,
    audioQuality: AudioQuality,
    connectivityManager: ConnectivityManager,
  ): Result<PlaybackData> =
    resolvePlayback(videoId, playlistId, audioQuality, connectivityManager, allowBotRetry = true)

  private fun streamCacheKey(
    videoId: String,
    audioQuality: AudioQuality,
    isLoggedIn: Boolean,
  ): String = "$videoId:${audioQuality.name}:$isLoggedIn:$forceOpusEnabled"

  private fun cachePlaybackData(
    cacheKey: String,
    data: PlaybackData,
  ) {
    if (streamCache.size >= MAX_STREAM_CACHE_ENTRIES) {
      val now = System.currentTimeMillis()
      streamCache.entries.removeIf { it.value.expiresAtMs <= now }
      if (streamCache.size >= MAX_STREAM_CACHE_ENTRIES) streamCache.clear()
    }
    val expiresAtMs =
      PlaybackResolutionPolicy.computeCacheExpiryMs(
        url = data.streamUrl,
        streamExpiresInSeconds = data.streamExpiresInSeconds,
      )
    if (expiresAtMs > System.currentTimeMillis()) {
      streamCache[cacheKey] = CachedPlayback(data, expiresAtMs)
    }
  }

  private fun effectiveExpiresInSeconds(url: String, defaultSeconds: Int): Int {
    val urlExpireSec = PlaybackResolutionPolicy.extractStreamExpireEpochSeconds(url)
    if (urlExpireSec != null) {
      val remaining = (urlExpireSec - (System.currentTimeMillis() / 1000L)).toInt()
      if (remaining > 0) return minOf(defaultSeconds, remaining)
    }
    return defaultSeconds
  }

  private suspend fun resolvePlayback(
    videoId: String,
    playlistId: String?,
    audioQuality: AudioQuality,
    connectivityManager: ConnectivityManager,
    allowBotRetry: Boolean,
  ): Result<PlaybackData> =
    runCatching {
      val isLoggedIn = !YouTube.cookie.isNullOrBlank()
      val cacheKey = streamCacheKey(videoId, audioQuality, isLoggedIn)
      if (playlistId == null) {
        val startedAt = System.nanoTime()
        val cached = streamCache[cacheKey]
        if (cached != null) {
          if (cached.expiresAtMs > System.currentTimeMillis()) {
            logResolutionStep(videoId, "url-cache", true, startedAt, "cache hit")
            return@runCatching cached.data
          } else {
            streamCache.remove(cacheKey, cached)
          }
        }
      }

      var mainData: PlaybackData? = null
      val mainFailure: PlaybackResolutionException? =
        try {
          mainData =
            fallbackPlaybackResponse(
              videoId = videoId,
              playlistId = playlistId,
              audioQuality = audioQuality,
              connectivityManager = connectivityManager,
              isLoggedIn = isLoggedIn,
            )
          if (mainData == null) PlaybackResolutionException.InvalidStream(videoId) else null
        } catch (e: CancellationException) {
          throw e
        } catch (e: PlaybackResolutionException) {
          e
        } catch (e: Exception) {
          Timber.tag(TAG).w("YouTube client chain failed (${e.javaClass.simpleName})")
          PlaybackResolutionException.Transient(videoId)
        }
      mainData?.let {
        if (playlistId == null) cachePlaybackData(cacheKey, it)
        return@runCatching it
      }
      val failure = requireNotNull(mainFailure)

      if (failure.kind == PlaybackResolutionPolicy.FailureKind.BOT_DETECTED) {
        if (allowBotRetry) {
          val startedAt = System.nanoTime()
          Timber.tag(TAG).i("YouTube bot response; invalidating tokens and rotating session")
          forceRefreshForVideo(videoId)
          poTokenGenerator.invalidate()
          BotDetectionMitigator.rotateSessionTokens(isLoggedIn = isLoggedIn)
          PlayerJsFetcher.invalidateCache()
          cachedStsValue = null
          cachedStsAtMs = 0L
          InnerTubeXResolver.onSessionChanged()
          logResolutionStep(videoId, "bot-recovery", true, startedAt, "session rotated")
          return@runCatching resolvePlayback(
              videoId = videoId,
              playlistId = playlistId,
              audioQuality = audioQuality,
              connectivityManager = connectivityManager,
              allowBotRetry = false,
            )
            .getOrThrow()
        }
        throw failure
      }
      if (!PlaybackResolutionPolicy.canRunEmergencyResolvers(failure.kind)) {
        throw failure
      }

      resolveInnerTubeXBackup(videoId, audioQuality)?.let {
        if (playlistId == null) cachePlaybackData(cacheKey, it)
        return@runCatching it
      }
      resolveNewPipeBackup(videoId)?.let {
        if (playlistId == null) cachePlaybackData(cacheKey, it)
        return@runCatching it
      }
      resolvePipedBackup(videoId)?.let {
        if (playlistId == null) cachePlaybackData(cacheKey, it)
        return@runCatching it
      }
      throw failure
    }

  private suspend fun resolveInnerTubeXBackup(
    videoId: String,
    audioQuality: AudioQuality,
  ): PlaybackData? {
    val startTier = startQualityTier(audioQuality)
    for (tier in PlaybackResolutionPolicy.qualityLadder(startTier)) {
      val startedAt = System.nanoTime()
      val extracted =
        try {
          withTimeoutOrNull(RESOLVER_STEP_TIMEOUT_MS) {
            InnerTubeXResolver.extract(
              videoId = videoId,
              maxKbps = tier.maxKbps,
              requireM4a = false,
            )
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          logResolutionStep(
            videoId,
            "InnerTubeX/${tier.name}",
            false,
            startedAt,
            e.javaClass.simpleName,
          )
          continue
        }
      if (extracted == null) {
        logResolutionStep(videoId, "InnerTubeX/${tier.name}", false, startedAt, "no stream or timeout")
        continue
      }

      val profileKey = "INNERTUBEX@${extracted.profileId}"
      if (!validateStatus(extracted.url, extracted.contentLength, extracted.clientName, videoId, profileKey)) {
        InnerTubeXResolver.onRefused(extracted.url)
        logResolutionStep(videoId, "$profileKey/${tier.name}", false, startedAt, "validation failed")
        continue
      }
      clientMemory.recordSuccess(videoId, profileKey)
      resolvedUrlClients[extracted.url] = videoId to profileKey
      val realBitrate = extracted.bitrate ?: (extracted.kbps * 1000)
      logResolutionStep(videoId, "$profileKey/${tier.name}", true, startedAt, "validated")
      return PlaybackData(
        audioConfig =
          PlayerResponse.PlayerConfig.AudioConfig(
            loudnessDb = extracted.loudnessDb,
            perceptualLoudnessDb = extracted.perceptualLoudnessDb,
          ),
        videoDetails = null,
        playbackTracking = null,
        format =
          PlayerResponse.StreamingData.Format(
            itag = if (extracted.itag > 0) extracted.itag else 251,
            url = extracted.url,
            mimeType = extracted.mimeType,
            bitrate = realBitrate,
            width = null,
            height = null,
            contentLength = extracted.contentLength,
            quality = if (extracted.kbps >= 240) "high" else "medium",
            fps = null,
            qualityLabel = null,
            averageBitrate = realBitrate,
            audioQuality =
              if (extracted.kbps >= 240) "AUDIO_QUALITY_HIGH" else "AUDIO_QUALITY_MEDIUM",
            approxDurationMs = null,
            audioSampleRate = extracted.sampleRate ?: 48000,
            audioChannels = 2,
            loudnessDb = extracted.loudnessDb,
            lastModified = null,
            signatureCipher = null,
            cipher = null,
            audioTrack = null,
          ),
        streamUrl = extracted.url,
        streamExpiresInSeconds = effectiveExpiresInSeconds(extracted.url, 21600),
        headers = extracted.headers,
      )
    }
    return null
  }

  private fun startQualityTier(audioQuality: AudioQuality): PlaybackResolutionPolicy.QualityTier =
    when {
      audioQuality.maxKbps <= 64 -> PlaybackResolutionPolicy.QualityTier.LOW
      audioQuality.maxKbps <= 160 -> PlaybackResolutionPolicy.QualityTier.HIGH
      else -> PlaybackResolutionPolicy.QualityTier.HIGHEST
    }

  private fun emergencyPlaybackData(
    streamUrl: String,
    bitrate: Int,
  ): PlaybackData =
    PlaybackData(
      audioConfig = null,
      videoDetails = null,
      playbackTracking = null,
      format =
        PlayerResponse.StreamingData.Format(
          itag = 251,
          url = streamUrl,
          mimeType = "audio/webm",
          bitrate = bitrate,
          width = null,
          height = null,
          contentLength = null,
          quality = "medium",
          fps = null,
          qualityLabel = null,
          averageBitrate = bitrate,
          audioQuality = "AUDIO_QUALITY_MEDIUM",
          approxDurationMs = null,
          audioSampleRate = 48000,
          audioChannels = 2,
          loudnessDb = null,
          lastModified = null,
          signatureCipher = null,
          cipher = null,
          audioTrack = null,
        ),
      streamUrl = streamUrl,
      streamExpiresInSeconds = effectiveExpiresInSeconds(streamUrl, 21600),
      headers = null,
    )

  private fun logResolutionStep(
    videoId: String,
    client: String,
    resolved: Boolean,
    startedAtNanos: Long,
    reason: String,
  ) {
    val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
    val line =
      "video=$videoId client=$client result=${if (resolved) "ok" else "miss"} " +
        "elapsedMs=$elapsedMs reason=$reason"
    Timber.tag(TAG).i("YouTube resolve $line")
    PlaybackLogManager.log(
      if (resolved) PlaybackLogLevel.INFO else PlaybackLogLevel.DEBUG,
      "YT resolve ${if (resolved) "ok" else "miss"} ($client)",
      line,
    )
  }

  private suspend fun resolveSignatureTimestampCached(videoId: String): Int? {
    val now = System.currentTimeMillis()
    val existing = cachedStsValue
    if (existing != null && now - cachedStsAtMs < STS_CACHE_TTL_MS) {
      return existing
    }
    val fromCipher = runCatching { CipherDeobfuscator.signatureTimestamp() }.getOrNull()
    val resolved =
      fromCipher ?: withTimeoutOrNull(8_000L) { getSignatureTimestampOrNull(videoId) }?.timestamp
    if (resolved != null) {
      cachedStsValue = resolved
      cachedStsAtMs = now
    }
    return resolved
  }

  private fun appendPoTokenIfNeeded(
    url: String,
    poToken: String?,
    client: YouTubeClient,
  ): String {
    if (!client.useWebPoTokens || poToken.isNullOrBlank()) return url
    if (Regex("""[?&]pot=""").containsMatchIn(url)) return url
    val separator = if ("?" in url) "&" else "?"
    return "$url${separator}pot=${Uri.encode(poToken)}"
  }

  private suspend fun fallbackPlaybackResponse(
    videoId: String,
    playlistId: String?,
    audioQuality: AudioQuality,
    connectivityManager: ConnectivityManager,
    isLoggedIn: Boolean,
  ): PlaybackData =
    withContext(Dispatchers.IO) {
      if (YouTube.visitorData.isNullOrBlank()) {
        withTimeoutOrNull(5_000L) { YouTube.visitorData() }
          ?.getOrNull()
          ?.let { YouTube.visitorData = it }
      }

      val isPrivateTrack = playlistId == "MLPT" || playlistId?.contains("MLPT") == true
      if (isPrivateTrack && !isLoggedIn) throw PlaybackResolutionException.LoginRequired(videoId)
      val startIndex =
        if (isPrivateTrack) PRIVATE_TRACK_STREAM_START_INDEX else NORMAL_CONTENT_STREAM_START_INDEX
      val orderedKeys =
        clientMemory.order(
          videoId,
          STREAM_FALLBACK_CLIENTS.drop(startIndex).map(::clientKey),
        )
      val clientsByKey = STREAM_FALLBACK_CLIENTS.associateBy(::clientKey)
      val clients = orderedKeys.mapNotNull(clientsByKey::get)
      val firstTier =
        startQualityTier(
          if (!isLoggedIn && !audioQuality.permitsHigh()) AudioQuality.MEDIUM else audioQuality,
        )
      var sawLoginRequired = false
      var sawBotDetection = false
      var sawTransientFailure = false
      var cachedSignatureTimestamp: Int? = null
      var signatureTimestampFetched = false
      var cachedPoTokenResult: PoTokenResult? = null
      var poTokenFetched = false

      for (client in clients) {
        val key = clientKey(client)
        val startedAt = System.nanoTime()
        if (client.loginRequired && !isLoggedIn) {
          logResolutionStep(videoId, key, false, startedAt, "requires login")
          continue
        }

        val sts =
          if (client.useSignatureTimestamp) {
            if (!signatureTimestampFetched) {
              signatureTimestampFetched = true
              cachedSignatureTimestamp = resolveSignatureTimestampCached(videoId)
            }
            cachedSignatureTimestamp
          } else null

        val poTokenResult =
          if (client.useWebPoTokens) {
            if (!poTokenFetched) {
              poTokenFetched = true
              val sessionBinding =
                if (isLoggedIn) YouTube.dataSyncId?.takeIf { it.isNotBlank() } ?: YouTube.visitorData
                else YouTube.visitorData
              cachedPoTokenResult =
                sessionBinding?.let { sessionId ->
                  withTimeoutOrNull(8_000L) {
                    poTokenGenerator.getWebClientPoToken(videoId, sessionId)
                  }
                }
            }
            cachedPoTokenResult
          } else null

        val playerPoToken =
          when {
            poTokenResult == null -> null
            client == WEB_REMIX -> poTokenResult.playerRequestPoToken
            else -> poTokenResult.videoBoundPoToken
          }

        val playerResult =
          withTimeoutOrNull(RESOLVER_STEP_TIMEOUT_MS) {
            YouTube.player(
              videoId = videoId,
              playlistId = playlistId,
              client = client,
              signatureTimestamp = sts,
              poToken = playerPoToken,
            )
          }
        if (playerResult == null) {
          sawTransientFailure = true
          logResolutionStep(videoId, key, false, startedAt, "player timeout")
          continue
        }
        val response = playerResult.getOrNull()
        if (response == null) {
          sawTransientFailure = true
          val err = playerResult.exceptionOrNull()
          val httpCode = (err as? ResponseException)?.response?.status?.value
          if (httpCode != null) {
            clientMemory.recordHttpResult(videoId, key, httpCode)
          }
          val reason =
            if (httpCode != null) "http=$httpCode" else err?.javaClass?.simpleName ?: "empty response"
          logResolutionStep(videoId, key, false, startedAt, reason)
          continue
        }

        val status = response.playabilityStatus.status
        val responseReason = response.playabilityStatus.reason.orEmpty()
        if (status != "OK") {
          val botMessage = "$status $responseReason"
          val isBot = BotDetectionMitigator.isBotDetectionError(botMessage)
          when (PlaybackResolutionPolicy.classifyPlayabilityFailure(status, responseReason, isBot)) {
            PlaybackResolutionPolicy.FailureKind.BOT_DETECTED -> sawBotDetection = true
            PlaybackResolutionPolicy.FailureKind.LOGIN_REQUIRED -> sawLoginRequired = true
            else -> Unit
          }
          logResolutionStep(
            videoId,
            key,
            false,
            startedAt,
            "status=$status reason=${responseReason.take(80)}",
          )
          continue
        }

        val triedItags = mutableSetOf<Int>()
        for (tier in PlaybackResolutionPolicy.qualityLadder(firstTier)) {
          val format =
            findFormatForTier(response, tier, connectivityManager, triedItags)
          if (format == null) {
            logResolutionStep(videoId, "$key/${tier.name}", false, startedAt, "no format")
            continue
          }
          triedItags += format.itag
          val resolved =
            withTimeoutOrNull(RESOLVER_STEP_TIMEOUT_MS) {
              findUrlOrNull(
                format = format,
                videoId = videoId,
                playerResponse = response,
                skipNewPipe = false,
                tryInnerTubeX = false,
                trySlowFallbacks = false,
              )
            }
          if (resolved == null) {
            logResolutionStep(videoId, "$key/${tier.name}", false, startedAt, "URL unresolved")
            continue
          }
          val (rawUrl, headers) = resolved
          val streamUrl = appendPoTokenIfNeeded(rawUrl, poTokenResult?.streamingDataPoToken, client)
          if (!validateStatus(streamUrl, format.contentLength, "$key/${tier.name}", videoId, key)) {
            logResolutionStep(videoId, "$key/${tier.name}", false, startedAt, "validation failed")
            continue
          }

          clientMemory.recordSuccess(videoId, key)
          resolvedUrlClients[streamUrl] = videoId to key
          logResolutionStep(videoId, "$key/${tier.name}", true, startedAt, "validated")
          return@withContext PlaybackData(
            audioConfig = response.playerConfig?.audioConfig,
            videoDetails = response.videoDetails,
            playbackTracking = response.playbackTracking,
            format = format,
            streamUrl = streamUrl,
            streamExpiresInSeconds =
              effectiveExpiresInSeconds(streamUrl, response.streamingData?.expiresInSeconds ?: 21600),
            headers = headers,
          )
        }
      }

      when {
        sawBotDetection -> throw PlaybackResolutionException.BotDetected(videoId)
        sawLoginRequired -> throw PlaybackResolutionException.LoginRequired(videoId)
        sawTransientFailure -> throw PlaybackResolutionException.Transient(videoId)
        else -> throw PlaybackResolutionException.InvalidStream(videoId)
      }
    }

  private suspend fun resolveNewPipeBackup(videoId: String): PlaybackData? {
    val startedAt = System.nanoTime()
    val streamUrls =
      try {
        withTimeoutOrNull(RESOLVER_STEP_TIMEOUT_MS) {
          extractionMutex.withLock { YouTube.getNewPipeStreamUrls(videoId) }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        logResolutionStep(videoId, "NewPipe", false, startedAt, e.javaClass.simpleName)
        return null
      }
    if (streamUrls.isNullOrEmpty()) {
      logResolutionStep(videoId, "NewPipe", false, startedAt, "no stream or timeout")
      return null
    }
    // Prefer standard audio-only itags (Opus/AAC) before falling back to first returned stream.
    val audioItags = setOf(251, 250, 249, 140, 141, 139, 171, 774)
    val preferred = streamUrls.firstOrNull { it.first in audioItags } ?: streamUrls.first()
    val streamUrl = preferred.second
    if (!validateStatus(streamUrl, null, "NewPipe", videoId, "NEWPIPE")) {
      logResolutionStep(videoId, "NewPipe", false, startedAt, "validation failed")
      return null
    }
    clientMemory.recordSuccess(videoId, "NEWPIPE")
    resolvedUrlClients[streamUrl] = videoId to "NEWPIPE"
    logResolutionStep(videoId, "NewPipe", true, startedAt, "itag=${preferred.first}")
    return emergencyPlaybackData(streamUrl, 128_000)
  }

  private suspend fun resolvePipedBackup(videoId: String): PlaybackData? {
    val startedAt = System.nanoTime()
    val resolved =
      try {
        withTimeoutOrNull(RESOLVER_STEP_TIMEOUT_MS) {
          val pipedUrl = "https://pipedapi.kavin.rocks/streams/$videoId"
          val pipedClient =
            httpClient
              .newBuilder()
              .connectTimeout(5, TimeUnit.SECONDS)
              .readTimeout(5, TimeUnit.SECONDS)
              .build()
          val request = okhttp3.Request.Builder().url(pipedUrl).build()
          pipedClient.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
              val body = response.body.string()
              val json = org.json.JSONObject(body)
              val audioStreams = json.optJSONArray("audioStreams")
              if (audioStreams != null && audioStreams.length() > 0) {
                var bestUrl: String? = null
                var bestBitrate = 0
                for (i in 0 until audioStreams.length()) {
                  val stream = audioStreams.optJSONObject(i) ?: continue
                  val url = stream.optString("url").takeIf { it.isNotEmpty() } ?: continue
                  val bitrate = stream.optInt("bitrate", 0)
                  if (bitrate >= bestBitrate) {
                    bestBitrate = bitrate
                    bestUrl = url
                  }
                }
                if (bestUrl != null) {
                  return@withTimeoutOrNull bestUrl to (if (bestBitrate > 0) bestBitrate else 128_000)
                }
              }
            }
            null
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        logResolutionStep(videoId, "Piped", false, startedAt, e.javaClass.simpleName)
        return null
      }
    if (resolved == null) {
      logResolutionStep(videoId, "Piped", false, startedAt, "no stream or timeout")
      return null
    }
    val (streamUrl, bitrate) = resolved
    if (!validateStatus(streamUrl, null, "Piped", videoId, "PIPED")) {
      logResolutionStep(videoId, "Piped", false, startedAt, "validation failed")
      return null
    }
    logResolutionStep(videoId, "Piped", true, startedAt, "validated")
    return emergencyPlaybackData(streamUrl, bitrate)
  }

  suspend fun playerResponseForMetadata(
    videoId: String,
    playlistId: String? = null,
  ): Result<PlayerResponse> {
    Timber.tag(logTag)
      .d(
        "Fetching metadata-only player response for videoId: $videoId using MAIN_CLIENT: ${MAIN_CLIENT.clientName}",
      )
    val mainResult =
      YouTube.player(
          videoId,
          playlistId,
          client = WEB_REMIX,
        )
        .onSuccess { Timber.tag(logTag).d("Successfully fetched metadata") }
        .onFailure { Timber.tag(logTag).e(it, "Failed to fetch metadata") }

    if (mainResult.getOrNull()?.playbackTracking?.videostatsPlaybackUrl?.baseUrl != null) {
      return mainResult
    }

    // WEB_REMIX without a PoToken frequently returns UNPLAYABLE with null playbackTracking,
    // which breaks YouTube Music history sync and episode progress reporting.
    val visitorData = YouTube.visitorData
    if (!visitorData.isNullOrEmpty()) {
      val poToken =
        runCatching { poTokenGenerator.getWebClientPoToken(videoId, visitorData)?.playerRequestPoToken }
          .getOrNull()
      if (!poToken.isNullOrEmpty()) {
        val poTokenResult =
          YouTube.player(
            videoId = videoId,
            playlistId = playlistId,
            client = WEB_REMIX,
            poToken = poToken,
          )
        if (poTokenResult.getOrNull()?.playbackTracking?.videostatsPlaybackUrl?.baseUrl != null) {
          return poTokenResult
        }
      }
    }

    for (fallbackClient in listOf(MOBILE, IOS, VISIONOS)) {
      val fallbackResult =
        YouTube.player(
          videoId = videoId,
          playlistId = playlistId,
          client = fallbackClient,
        )
      if (fallbackResult.getOrNull()?.playbackTracking?.videostatsPlaybackUrl?.baseUrl != null) {
        Timber.tag(logTag)
          .d("Fetched playbackTracking via fallback client: ${fallbackClient.clientName}")
        return fallbackResult
      }
    }

    return mainResult
  }

  private fun findFormatForTier(
    playerResponse: PlayerResponse,
    tier: PlaybackResolutionPolicy.QualityTier,
    connectivityManager: ConnectivityManager,
    excludedItags: Set<Int> = emptySet(),
  ): PlayerResponse.StreamingData.Format? {
    Timber.tag(logTag)
      .d(
        "Finding format with tier=${tier.name} (maxKbps=${tier.maxKbps}), network metered: ${connectivityManager.isActiveNetworkMetered}, forceOpus: $forceOpusEnabled",
      )

    val availableFormats =
      playerResponse.streamingData?.adaptiveFormats?.filter { it.isAudio && it.isOriginal }
        ?: emptyList()
    if (availableFormats.isEmpty()) {
      Timber.tag(logTag).d("No suitable audio format found")
      return null
    }

    val selected =
      PlaybackResolutionPolicy.selectFormatForTier(
        candidates =
          availableFormats.map {
            PlaybackResolutionPolicy.FormatCandidate(
              itag = it.itag,
              bitrate = it.bitrate,
              isWebm = it.mimeType.contains("audio/webm"),
            )
          },
        tier = tier,
        forceOpus = forceOpusEnabled,
        excludedItags = excludedItags,
      ) ?: return null

    val format = availableFormats.firstOrNull { it.itag == selected.itag }
    if (format != null) {
      Timber.tag(logTag).d("Selected format: ${format.mimeType}, bitrate: ${format.bitrate}")
    }
    return format
  }

  /**
   * Validates that [url] actually serves playable bytes before handing it to ExoPlayer:
   * 1. When [contentLength] exceeds [VALIDATION_CHUNK_LENGTH], issues a fast `HEAD` on the final
   *    byte to immediately reject ~1 MiB preview-capped URLs.
   * 2. Issues a `GET` for the first ~512 KB chunk (`Range: bytes=0-...`) and reads the stream body
   *    to catch truncated or mid-stream 403 URLs.
   * 3. Records terminal HTTP refusal codes (403/404/410/416) in [clientMemory] for the 10-minute
   *    per-video client cooldown.
   */
  private fun validateStatus(
    url: String,
    contentLength: Long? = null,
    label: String = "",
    videoId: String? = null,
    clientKey: String? = null,
  ): Boolean {
    Timber.tag(logTag).d("Validating stream URL status ($label)")
    val extraHeaders =
      echo.music.iad1tya.utils.InnerTubeXResolver.headersFor(url)
        ?: echo.music.iad1tya.utils.PlayerClient.forStreamUrl(url).mediaHeaders()

    fun applyCommonHeaders(builder: okhttp3.Request.Builder, range: String) {
      builder.url(url).addHeader("Range", range)
      for ((k, v) in extraHeaders) {
        builder.header(k, v)
      }
      YouTube.cookie?.let { cookie -> builder.addHeader("Cookie", cookie) }
    }

    try {
      if (contentLength != null && contentLength > VALIDATION_CHUNK_LENGTH) {
        val tailRange = "bytes=${contentLength - 1}-${contentLength - 1}"
        val headReq = okhttp3.Request.Builder().head().apply { applyCommonHeaders(this, tailRange) }.build()
        httpClient.newCall(headReq).execute().use { headResp ->
          val code = headResp.code
          if (!headResp.isSuccessful && code != 405) {
            if (videoId != null && clientKey != null) {
              clientMemory.recordHttpResult(videoId, clientKey, code)
            }
            Timber.tag(logTag)
              .w("Stream tail probe REJECTED: code=$code range=$tailRange $label ${describeStreamUrl(url)}")
            return false
          }
        }
      }

      val expectedChunkBytes =
        if (contentLength != null && contentLength > 0) {
          minOf(VALIDATION_CHUNK_LENGTH, contentLength)
        } else {
          VALIDATION_CHUNK_LENGTH
        }
      val firstRange = "bytes=0-${expectedChunkBytes - 1}"
      val getReq = okhttp3.Request.Builder().get().apply { applyCommonHeaders(this, firstRange) }.build()

      httpClient.newCall(getReq).execute().use { response ->
        val code = response.code
        if (!response.isSuccessful) {
          if (videoId != null && clientKey != null) {
            clientMemory.recordHttpResult(videoId, clientKey, code)
          }
          Timber.tag(logTag)
            .w("Stream chunk probe REJECTED: code=$code range=$firstRange $label ${describeStreamUrl(url)}")
          return false
        }

        val stream = response.body.byteStream()
        val buffer = ByteArray(16 * 1024)
        var totalRead = 0L
        while (totalRead < expectedChunkBytes) {
          val toRead = minOf(buffer.size.toLong(), expectedChunkBytes - totalRead).toInt()
          val read = stream.read(buffer, 0, toRead)
          if (read == -1) break
          totalRead += read
        }

        if (totalRead <= 0L || (contentLength != null && totalRead < expectedChunkBytes)) {
          if (videoId != null && clientKey != null) {
            clientMemory.recordHttpResult(videoId, clientKey, 403)
          }
          Timber.tag(logTag)
            .w(
              "Stream chunk probe TRUNCATED: read=$totalRead expected=$expectedChunkBytes $label ${describeStreamUrl(url)}",
            )
          return false
        }

        Timber.tag(logTag)
          .d("Stream chunk probe accepted: code=$code read=$totalRead range=$firstRange $label")
        return true
      }
    } catch (e: java.io.IOException) {
      Timber.tag(logTag).w(e, "Stream chunk probe failed (IO) for $label")
      return false
    } catch (e: Exception) {
      Timber.tag(logTag).e(e, "Stream URL validation failed with exception")
      reportException(e)
    }
    return false
  }

  data class SignatureTimestampResult(val timestamp: Int?, val isAgeRestricted: Boolean)

  private suspend fun getSignatureTimestampOrNull(videoId: String): SignatureTimestampResult {
    Timber.tag(logTag).d("Getting signature timestamp for videoId: $videoId")
    val result = extractionMutex.withLock { NewPipeExtractor.getSignatureTimestamp(videoId) }
    return result.fold(
      onSuccess = { timestamp ->
        Timber.tag(logTag).d("Signature timestamp obtained: $timestamp")
        SignatureTimestampResult(timestamp, isAgeRestricted = false)
      },
      onFailure = { error ->
        val isAgeRestricted =
          error.message?.contains("age-restricted", ignoreCase = true) == true ||
            error.cause?.message?.contains("age-restricted", ignoreCase = true) == true
        if (isAgeRestricted) {
          Timber.tag(logTag).d("Age-restricted content detected from NewPipe")
          Timber.tag(TAG).i("Age-restricted detected early via NewPipe: videoId=$videoId")
        } else {
          Timber.tag(logTag).e(error, "Failed to get signature timestamp")
          reportException(error)
        }
        SignatureTimestampResult(null, isAgeRestricted)
      },
    )
  }

  private suspend fun findUrlOrNull(
    format: PlayerResponse.StreamingData.Format,
    videoId: String,
    playerResponse: PlayerResponse,
    skipNewPipe: Boolean = false,
    tryInnerTubeX: Boolean = true,
    trySlowFallbacks: Boolean = true,
  ): Pair<String, Map<String, String>?>? {
    val engine = playbackEngine
    Timber.tag(logTag)
      .d(
        "Finding stream URL for format: ${format.mimeType}, videoId: $videoId, engine: $engine, skipNewPipe: $skipNewPipe",
      )

    // First check if format already has a URL
    if (!format.url.isNullOrEmpty()) {
      Timber.tag(logTag).d("Using URL from format directly")
      return format.url!! to null
    }

    // --- InnerTubeX Path ---
    if (tryInnerTubeX) {
      try {
        val extracted = InnerTubeXResolver.extract(videoId, format.bitrate / 1000)
        if (extracted != null) {
          Timber.tag(logTag).d("Stream URL obtained via InnerTubeX (client: ${extracted.clientName})")
          return extracted.url to extracted.headers
        }
      } catch (e: Exception) {
        Timber.tag(logTag).e(e, "InnerTubeX extraction failed")
      }
    }

    // --- PoToken / CipherDeobfuscator path ---
    val useCipher =
      engine == echo.music.iad1tya.constants.PlaybackEngine.POTOKEN ||
        engine == echo.music.iad1tya.constants.PlaybackEngine.AUTO
    if (useCipher) {
      val signatureCipher = format.signatureCipher ?: format.cipher
      if (!signatureCipher.isNullOrEmpty()) {
        Timber.tag(logTag)
          .d("Format has signatureCipher, using custom deobfuscation (engine=$engine)")
        try {
          val customDeobfuscatedUrl =
            CipherDeobfuscator.deobfuscateStreamUrl(signatureCipher, videoId)
          if (customDeobfuscatedUrl != null) {
            Timber.tag(logTag).d("Stream URL obtained via custom cipher deobfuscation")
            return customDeobfuscatedUrl to null
          }
        } catch (e: Exception) {
          Timber.tag(logTag).e(e, "Custom cipher deobfuscation failed")
        }
        Timber.tag(logTag).d("Custom cipher deobfuscation failed or returned null")
      }
    }

    // --- BravePipe / NewPipeExtractor path ---
    val useBravePipe =
      engine == echo.music.iad1tya.constants.PlaybackEngine.BRAVEPIPE ||
        engine == echo.music.iad1tya.constants.PlaybackEngine.AUTO
    if (useBravePipe) {
      if (skipNewPipe) {
        Timber.tag(logTag).d("Skipping NewPipe methods for age-restricted content")
      } else {
        // Try to get URL using NewPipeExtractor signature deobfuscation
        try {
          val deobfuscatedUrl = extractionMutex.withLock {
            NewPipeExtractor.getStreamUrl(format, videoId)
          }
          if (deobfuscatedUrl != null) {
            Timber.tag(logTag).d("Stream URL obtained via NewPipe deobfuscation")
            return deobfuscatedUrl to null
          }
        } catch (e: Exception) {
          Timber.tag(logTag).e(e, "NewPipe deobfuscation failed")
        }

        // Fallback: try to get URL from StreamInfo
        if (trySlowFallbacks) {
          Timber.tag(logTag).d("Trying StreamInfo fallback for URL")
          try {
            val streamUrls = extractionMutex.withLock { YouTube.getNewPipeStreamUrls(videoId) }
            if (streamUrls.isNotEmpty()) {
              val streamUrl = streamUrls.find { it.first == format.itag }?.second
              if (streamUrl != null) {
                Timber.tag(logTag).d("Stream URL obtained from StreamInfo")
                return streamUrl to null
              }

              // If exact itag not found, try to find any audio stream
              val audioStream =
                streamUrls
                  .find { urlPair ->
                    playerResponse.streamingData?.adaptiveFormats?.any {
                      it.itag == urlPair.first && it.isAudio
                    } == true
                  }
                  ?.second

              if (audioStream != null) {
                Timber.tag(logTag).d("Audio stream URL obtained from StreamInfo (different itag)")
                return audioStream to null
              }
            }
          } catch (e: Exception) {
            Timber.tag(logTag).e(e, "StreamInfo fallback failed")
          }
        }
      }
    }

    // --- Emergency Piped API Fallback ---
    if (!trySlowFallbacks) return null
    Timber.tag(logTag).d("Trying Emergency Piped API Fallback")
    try {
      val pipedUrl = "https://pipedapi.kavin.rocks/streams/$videoId"
      val request = okhttp3.Request.Builder().url(pipedUrl).build()
      httpClient.newCall(request).execute().use { response ->
        if (response.isSuccessful) {
          val body = response.body.string()
          val json = org.json.JSONObject(body)
          val audioStreams = json.optJSONArray("audioStreams")
          if (audioStreams != null && audioStreams.length() > 0) {
            var bestUrl: String? = null
            var bestBitrate = 0
            for (i in 0 until audioStreams.length()) {
              val stream = audioStreams.optJSONObject(i)
              if (stream != null) {
                val url = stream.optString("url").takeIf { it.isNotEmpty() }
                val bitrate = stream.optInt("bitrate", 0)
                if (url != null && bitrate > bestBitrate) {
                  bestBitrate = bitrate
                  bestUrl = url
                }
              }
            }
            if (bestUrl != null) {
              Timber.tag(logTag).d("Stream URL obtained via Emergency Piped API")
              return bestUrl to null
            }
          }
        }
      }
    } catch (e: Exception) {
      Timber.tag(logTag).e(e, "Piped API fallback failed")
    }

    Timber.tag(logTag).e("Failed to get stream URL")
    return null
  }

  fun onStreamRefused(url: String, httpCode: Int) {
    val entry = resolvedUrlClients.remove(url) ?: return
    val (videoId, clientKey) = entry
    clientMemory.recordHttpResult(videoId, clientKey, httpCode)
    if (PlaybackResolutionPolicy.isRefusal(httpCode)) {
      streamCache.keys.removeIf { it.startsWith("$videoId:") }
      Timber.tag(TAG).w("Stream refused mid-playback: video=$videoId client=$clientKey code=$httpCode")
    }
  }

  fun forceRefreshForVideo(videoId: String) {
    Timber.tag(logTag).d("Force refreshing for videoId: $videoId")
    streamCache.keys.removeIf { it.startsWith("$videoId:") }
    resolvedUrlClients.entries.removeIf { it.value.first == videoId }
  }
}
