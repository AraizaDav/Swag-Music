package echo.music.iad1tya.utils.potoken

import android.os.Looper
import android.webkit.CookieManager
import echo.music.iad1tya.utils.cipher.CipherDeobfuscator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

class PoTokenGenerator {
  private val TAG = "PoTokenGenerator"

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  private val webViewSupported by lazy { runCatching { CookieManager.getInstance() }.isSuccess }
  private var webViewBadImpl = false // whether the system has a bad WebView implementation

  private val webPoTokenGenLock = Mutex()
  private var webPoTokenSessionId: String? = null
  private var webPoTokenStreamingPot: String? = null
  private var webPoTokenGenerator: PoTokenWebView? = null

  fun initialize() {
    if (!webViewSupported || webViewBadImpl) return
    scope.launch {
      try {
        webPoTokenGenLock.withLock {
          if (webPoTokenGenerator == null) {
            Timber.tag(TAG).d("Pre-initializing PoTokenWebView in background...")
            webPoTokenSessionId = "init-" + System.currentTimeMillis()
            val generator = PoTokenWebView.getNewPoTokenGenerator(CipherDeobfuscator.appContext)
            webPoTokenGenerator = generator
            webPoTokenStreamingPot = generator.generatePoToken(webPoTokenSessionId!!)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Timber.tag(TAG).e(e, "Failed to pre-initialize PoTokenWebView")
      }
    }
  }

  fun close() {
    scope.cancel()
  }

  suspend fun invalidate() {
    val toClose =
      withTimeoutOrNull(1_000L) {
        webPoTokenGenLock.withLock {
          val current = webPoTokenGenerator
          webPoTokenGenerator = null
          webPoTokenStreamingPot = null
          webPoTokenSessionId = null
          current
        }
      }
    if (toClose != null) {
      withContext(Dispatchers.Main) {
        runCatching { toClose.close() }
          .onFailure { Timber.tag(TAG).w(it, "Failed to close PoTokenWebView during invalidation") }
      }
    }
  }

  fun getWebClientPoToken(videoId: String, sessionId: String): PoTokenResult? {
    Timber.tag(TAG).d("getWebClientPoToken called: videoId=$videoId, sessionLen=${sessionId.length}")
    Timber.tag(TAG).d("WebView state: supported=$webViewSupported, badImpl=$webViewBadImpl")
    if (!webViewSupported || webViewBadImpl) {
      Timber.tag(TAG)
        .d("WebView not available: supported=$webViewSupported, badImpl=$webViewBadImpl")
      return null
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      Timber.tag(TAG).w("getWebClientPoToken called on main thread; skipping to avoid deadlock")
      return null
    }

    return try {
      Timber.tag(TAG)
        .d("Calling runBlocking to generate poToken (timeout=${POTOKEN_TIMEOUT_MS}ms)...")
      runBlocking {
        withTimeout(POTOKEN_TIMEOUT_MS) {
          getWebClientPoToken(videoId, sessionId, forceRecreate = false)
        }
      }
    } catch (e: TimeoutCancellationException) {
      // The WebView's sandboxed process can be culled by the OS (storage pressure, low
      // memory, etc.) which leaves the PoToken WebView call hung indefinitely. Cap it so
      // playerResponseForPlayback can fall through to non-PoToken fallback clients (e.g.
      // ANDROID_VR) instead of blocking the entire playback path.
      Timber.tag(TAG)
        .w("poToken generation timed out after ${POTOKEN_TIMEOUT_MS}ms; proceeding without PoToken")
      runBlocking {
        val generatorToClose =
          withTimeoutOrNull(1_000L) {
            webPoTokenGenLock.withLock {
              val current = webPoTokenGenerator
              webPoTokenGenerator = null
              webPoTokenStreamingPot = null
              webPoTokenSessionId = null
              current
            }
          }
        if (generatorToClose != null) {
          val closeJob =
            scope.launch(Dispatchers.Main) {
              try {
                generatorToClose.close()
              } catch (closeEx: Exception) {
                Timber.tag(TAG).e(closeEx, "Exception closing PoTokenWebView during timeout cleanup")
              }
            }
          withTimeoutOrNull(1_000L) { closeJob.join() }
        }
      }
      null
    } catch (e: Exception) {
      Timber.tag(TAG).e(e, "poToken generation exception: ${e.javaClass.simpleName}: ${e.message}")
      when (e) {
        is BadWebViewException -> {
          Timber.tag(TAG).e(e, "Could not obtain poToken because WebView is broken")
          webViewBadImpl = true
          null
        }
        else -> throw e // includes PoTokenException
      }
    }
  }

  private companion object {
    // Healthy cold-start (WebView spin-up + botguard JS + token gen) is ~2–5s in practice;
    // 8s leaves slack for a slow device without making the user wait too long before the
    // fallback chain (ANDROID_VR, etc.) takes over when the WebView hangs.
    const val POTOKEN_TIMEOUT_MS = 8_000L
  }

  /**
   * @param forceRecreate whether to force the recreation of [webPoTokenGenerator], to be used in
   *   case the current [webPoTokenGenerator] threw an error last time
   *   [PoTokenWebView.generatePoToken] was called
   */
  private suspend fun getWebClientPoToken(
    videoId: String,
    sessionId: String,
    forceRecreate: Boolean,
  ): PoTokenResult {
    Timber.tag(TAG).d("Web poToken requested: videoId=$videoId, sessionLen=${sessionId.length}")

    val (poTokenGenerator, streamingPot, hasBeenRecreated) =
      webPoTokenGenLock.withLock {
        val shouldRecreate =
          forceRecreate ||
            webPoTokenGenerator == null ||
            webPoTokenGenerator!!.isExpired ||
            webPoTokenSessionId != sessionId

        if (shouldRecreate) {
          Timber.tag(TAG).d("Creating new PoTokenWebView (forceRecreate=$forceRecreate)")
          webPoTokenSessionId = sessionId

          withContext(Dispatchers.Main) { webPoTokenGenerator?.close() }

          // create a new webPoTokenGenerator
          webPoTokenGenerator = PoTokenWebView.getNewPoTokenGenerator(CipherDeobfuscator.appContext)

          // The streaming poToken needs to be generated exactly once before generating
          // any other (player) tokens.
          webPoTokenStreamingPot = webPoTokenGenerator!!.generatePoToken(webPoTokenSessionId!!)
          Timber.tag(TAG)
            .d("Streaming poToken generated (len=${webPoTokenStreamingPot?.length ?: 0})")
        }

        Triple(webPoTokenGenerator!!, webPoTokenStreamingPot!!, shouldRecreate)
      }

    val playerPot =
      try {
        poTokenGenerator.generatePoToken(videoId)
      } catch (throwable: Throwable) {
        if (hasBeenRecreated) {
          // the poTokenGenerator has just been recreated (and possibly this is already the
          // second time we try), so there is likely nothing we can do
          throw throwable
        } else {
          // retry, this time recreating the [webPoTokenGenerator] from scratch;
          // this might happen for example if the app goes in the background and the WebView
          // content is lost
          Timber.tag(TAG).e(throwable, "Failed to obtain poToken, retrying")
          return getWebClientPoToken(videoId = videoId, sessionId = sessionId, forceRecreate = true)
        }
      }

    Timber.tag(TAG)
      .d(
        "poToken generated successfully (sessionLen=${streamingPot.length}, videoLen=${playerPot.length})",
      )

    /*
     * Content binding, per yt-dlp's `get_webpo_content_binding` and NewPipe's
     * PoTokenProviderImpl:
     *   - GVS context (the `pot=` appended to a googlevideo URL) -> bound to the SESSION,
     *     i.e. dataSyncId when authenticated, visitor_data otherwise.
     *   - PLAYER context (`serviceIntegrityDimensions` in the /player body) -> bound to the
     *     video id, with WEB_REMIX special-cased back into the session branch.
     */
    return PoTokenResult(
      playerRequestPoToken = streamingPot,
      streamingDataPoToken = streamingPot,
      videoBoundPoToken = playerPot,
    )
  }
}
