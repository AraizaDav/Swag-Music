package echo.music.iad1tya.utils

/** Safe, typed failures returned by the YouTube-only stream resolver. */
internal sealed class PlaybackResolutionException(
  val kind: PlaybackResolutionPolicy.FailureKind,
  videoId: String,
  message: String,
) : Exception("$message (videoId=$videoId)") {
  class LoginRequired(videoId: String) :
    PlaybackResolutionException(
      PlaybackResolutionPolicy.FailureKind.LOGIN_REQUIRED,
      videoId,
      "LOGIN_REQUIRED: Sign in to YouTube Music to play this track",
    )

  class BotDetected(videoId: String) :
    PlaybackResolutionException(
      PlaybackResolutionPolicy.FailureKind.BOT_DETECTED,
      videoId,
      "YouTube rejected this session as automated",
    )

  class InvalidStream(videoId: String) :
    PlaybackResolutionException(
      PlaybackResolutionPolicy.FailureKind.STREAM_INVALID,
      videoId,
      "YouTube did not return a validated audio stream",
    )

  class Transient(videoId: String) :
    PlaybackResolutionException(
      PlaybackResolutionPolicy.FailureKind.TRANSIENT,
      videoId,
      "YouTube stream resolution timed out or failed",
    )
}
