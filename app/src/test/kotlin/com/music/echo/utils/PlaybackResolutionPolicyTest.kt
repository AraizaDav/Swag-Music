package echo.music.iad1tya.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackResolutionPolicyTest {
  @Test
  fun configuredClientOrderMatchesExpectedChain() {
    assertEquals(
      listOf("VISIONOS", "ANDROID_VR_1_65_10", "WEB_REMIX", "WEB", "MWEB", "WEB_CREATOR", "TVHTML5", "IOS"),
      PlaybackResolutionPolicy.clientSequence,
    )
    val memory = YouTubeClientMemory()
    val configured = PlaybackResolutionPolicy.clientSequence

    assertEquals(configured, memory.order("video", configured))
  }

  @Test
  fun lastSuccessfulClientMovesToTheFrontForThatVideo() {
    val memory = YouTubeClientMemory()
    val configured = listOf("VISIONOS_0.1", "ANDROID_VR_1.65.10", "WEB_REMIX_1.20260213.01.00")
    memory.recordSuccess("video", "WEB_REMIX_1.20260213.01.00")

    assertEquals(
      listOf("WEB_REMIX_1.20260213.01.00", "VISIONOS_0.1", "ANDROID_VR_1.65.10"),
      memory.order("video", configured),
    )
    assertEquals(configured, memory.order("another-video", configured))
  }

  @Test
  fun refusalCodesExcludeOnlyThatVideoClientForTenMinutes() {
    var nowMs = 1_000L
    val memory = YouTubeClientMemory { nowMs }
    val configured = listOf("VISIONOS_0.1", "ANDROID_VR_1.65.10")

    listOf(403, 404, 410, 416).forEach { code ->
      memory.recordSuccess("video-$code", "VISIONOS_0.1")
      memory.recordHttpResult("video-$code", "VISIONOS_0.1", code)
      assertTrue(memory.isRefused("video-$code", "VISIONOS_0.1"))
      assertNull(memory.lastSuccessful("video-$code"))
      assertEquals(listOf("ANDROID_VR_1.65.10"), memory.order("video-$code", configured))
      assertFalse(memory.isRefused("other-video", "VISIONOS_0.1"))
    }
    memory.recordHttpResult("video-200", "VISIONOS_0.1", 200)
    assertEquals(configured, memory.order("video-200", configured))

    nowMs += PlaybackResolutionPolicy.REFUSAL_COOLDOWN_MS
    assertFalse(memory.isRefused("video-403", "VISIONOS_0.1"))
    assertEquals(configured, memory.order("video-403", configured))
  }

  @Test
  fun qualityRetriesDescendAndSelectDistinctFormatsPerTier() {
    assertEquals(
      listOf(
        PlaybackResolutionPolicy.QualityTier.HIGHEST,
        PlaybackResolutionPolicy.QualityTier.HIGH,
        PlaybackResolutionPolicy.QualityTier.LOW,
      ),
      PlaybackResolutionPolicy.qualityLadder(),
    )

    val formats =
      listOf(
        PlaybackResolutionPolicy.FormatCandidate(itag = 251, bitrate = 256_000, isWebm = true),
        PlaybackResolutionPolicy.FormatCandidate(itag = 250, bitrate = 140_000, isWebm = true),
        PlaybackResolutionPolicy.FormatCandidate(itag = 249, bitrate = 64_000, isWebm = true),
      )

    val highest =
      PlaybackResolutionPolicy.selectFormatForTier(
        formats,
        PlaybackResolutionPolicy.QualityTier.HIGHEST,
        forceOpus = false,
      )
    val high =
      PlaybackResolutionPolicy.selectFormatForTier(
        formats,
        PlaybackResolutionPolicy.QualityTier.HIGH,
        forceOpus = false,
        excludedItags = setOf(251),
      )
    val low =
      PlaybackResolutionPolicy.selectFormatForTier(
        formats,
        PlaybackResolutionPolicy.QualityTier.LOW,
        forceOpus = false,
        excludedItags = setOf(251, 250),
      )

    assertEquals(251, highest?.itag)
    assertEquals(250, high?.itag)
    assertEquals(249, low?.itag)
  }

  @Test
  fun loginErrorsDoNotTriggerBackupsAndAreNotMisclassifiedAsBot() {
    val ageReason = "Sign in to confirm your age"
    assertFalse(BotDetectionMitigator.isBotDetectionError("LOGIN_REQUIRED $ageReason"))
    assertTrue(BotDetectionMitigator.isBotDetectionError("LOGIN_REQUIRED Sign in to confirm you're not a bot"))

    val loginFailure =
      PlaybackResolutionPolicy.classifyPlayabilityFailure(
        status = "LOGIN_REQUIRED",
        reason = ageReason,
        isBotDetected = BotDetectionMitigator.isBotDetectionError("LOGIN_REQUIRED $ageReason"),
      )
    assertEquals(PlaybackResolutionPolicy.FailureKind.LOGIN_REQUIRED, loginFailure)
    assertFalse(PlaybackResolutionPolicy.canRunEmergencyResolvers(loginFailure))
    assertFalse(PlaybackResolutionPolicy.canRunEmergencyResolvers(PlaybackResolutionPolicy.FailureKind.BOT_DETECTED))
    assertTrue(PlaybackResolutionPolicy.canRunEmergencyResolvers(PlaybackResolutionPolicy.FailureKind.STREAM_INVALID))
    assertTrue(PlaybackResolutionPolicy.canRunEmergencyResolvers(PlaybackResolutionPolicy.FailureKind.TRANSIENT))
  }

  @Test
  fun urlExpiryParsingUsesRealExpireQueryParam() {
    val nowMs = 1_700_000_000_000L
    val urlExpireSec = 1_700_003_600L // +1 hour
    val url = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&expire=$urlExpireSec&c=VISIONOS"

    assertEquals(urlExpireSec, PlaybackResolutionPolicy.extractStreamExpireEpochSeconds(url))
    assertEquals(
      urlExpireSec * 1000L - PlaybackResolutionPolicy.URL_EXPIRY_SAFETY_MARGIN_MS,
      PlaybackResolutionPolicy.computeCacheExpiryMs(url, streamExpiresInSeconds = 21600, nowMs = nowMs),
    )
  }
}
