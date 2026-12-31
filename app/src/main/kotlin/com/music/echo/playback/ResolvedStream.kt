package echo.music.iad1tya.playback

import androidx.core.net.toUri
import androidx.media3.datasource.DataSpec
import echo.music.iad1tya.utils.InnerTubeXResolver
import echo.music.iad1tya.utils.PlaybackResolutionPolicy
import echo.music.iad1tya.utils.PlayerClient
import echo.music.iad1tya.utils.YTPlayerUtils.PlaybackData

internal data class ResolvedStream(
  val url: String,
  val expiresAtMs: Long,
  val headers: Map<String, String>,
  val isFromExtension: Boolean = false,
) {
  fun resolve(dataSpec: DataSpec): DataSpec =
    dataSpec
      .buildUpon()
      .setUri(url.toUri())
      .setHttpRequestHeaders(dataSpec.httpRequestHeaders + headers)
      .build()

  companion object {
    fun from(
      playbackData: PlaybackData,
      nowMs: Long = System.currentTimeMillis(),
      isFromExtension: Boolean = false,
    ): ResolvedStream {
      val hasExplicitUrlExpiry =
        PlaybackResolutionPolicy.extractStreamExpireEpochSeconds(playbackData.streamUrl) != null
      val expiresAtMs =
        if (hasExplicitUrlExpiry) {
          PlaybackResolutionPolicy.computeCacheExpiryMs(
            url = playbackData.streamUrl,
            streamExpiresInSeconds = playbackData.streamExpiresInSeconds,
            nowMs = nowMs,
          )
        } else {
          nowMs + playbackData.streamExpiresInSeconds * 1000L
        }
      return ResolvedStream(
        url = playbackData.streamUrl,
        expiresAtMs = expiresAtMs,
        headers =
          playbackData.headers
            ?: InnerTubeXResolver.headersFor(playbackData.streamUrl)
            ?: PlayerClient.forStreamUrl(playbackData.streamUrl).mediaHeaders(),
        isFromExtension = isFromExtension,
      )
    }
  }
}
