package com.example.player

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject

class YouTubePlayerController(
    private val onReadyCallback: () -> Unit,
    private val onStateChangeCallback: (Int) -> Unit,
    private val onTimeUpdateCallback: (Float) -> Unit,
    private val onErrorCallback: (Int) -> Unit
) {
    var webView: WebView? = null
        private set

    private var contextWrapper: MutableContextWrapper? = null
    private var isPlayerReady = false
    private var pendingVideo: Pair<String, Float>? = null
    private var fullscreenCustomView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var fullscreenWindowState: FullscreenWindowState? = null

    var isFullscreen by mutableStateOf(false)
        private set

    @SuppressLint("SetJavaScriptEnabled")
    fun getOrCreateWebView(context: Context): WebView {
        webView?.let { existing ->
            contextWrapper?.baseContext = context
            (existing.parent as? ViewGroup)?.removeView(existing)
            return existing
        }

        val wrapper = MutableContextWrapper(context)
        contextWrapper = wrapper

        val wv = WebView(wrapper).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadsImagesAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                setSupportMultipleWindows(false)
                useWideViewPort = true
                loadWithOverviewMode = true
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(
                    view: View,
                    callback: CustomViewCallback
                ) {
                    showFullscreenCustomView(view, callback)
                }

                override fun onHideCustomView() {
                    hideFullscreenCustomView()
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    if (request.isForMainFrame) {
                        val host = uri.host.orEmpty()
                        if (!host.contains("youtube.com") && !host.contains("youtu.be")) {
                            return true
                        }
                        if (uri.path?.startsWith("/watch") == true) {
                            runCatching {
                                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }
                            return true
                        }
                    }
                    return false
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        (view?.parent as? ViewGroup)?.removeView(view)
                        view?.destroy()
                        if (webView === view) {
                            webView = null
                            isPlayerReady = false
                        }
                        onErrorCallback(-1)
                        return true
                    }
                    return super.onRenderProcessGone(view, detail)
                }
            }

            addJavascriptInterface(PlayerJsBridge(), "AndroidBridge")
            loadDataWithBaseURL(
                PLAYER_ORIGIN,
                PLAYER_HTML,
                "text/html",
                "UTF-8",
                null
            )
        }
        webView = wv
        return wv
    }

    fun loadVideo(videoId: String, startSeconds: Float = 0f) {
        if (videoId.isBlank()) return
        if (!isPlayerReady) {
            pendingVideo = videoId to startSeconds
            return
        }
        val safeId = JSONObject.quote(videoId)
        val safeStart = startSeconds.coerceAtLeast(0f)
        evaluateJs("window.ytLoadVideo($safeId, $safeStart);")
    }

    fun play() {
        if (isPlayerReady) evaluateJs("window.ytPlay();")
    }

    fun pause() {
        if (isPlayerReady) evaluateJs("window.ytPause();")
    }

    fun stop() {
        pendingVideo = null
        if (isPlayerReady) evaluateJs("window.ytStop();")
    }

    fun requestCurrentTime() {
        if (isPlayerReady) evaluateJs("window.ytEmitCurrentTime();")
    }

    fun release() {
        hideFullscreenCustomView()
        webView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeJavascriptInterface("AndroidBridge")
            wv.destroy()
        }
        webView = null
        contextWrapper = null
        isPlayerReady = false
    }

    fun hideFullscreenCustomView() {
        val view = fullscreenCustomView ?: return
        val callback = fullscreenCallback
        val windowState = fullscreenWindowState
        fullscreenCustomView = null
        fullscreenCallback = null
        fullscreenWindowState = null
        isFullscreen = false

        (view.parent as? ViewGroup)?.removeView(view)
        callback?.onCustomViewHidden()

        val activity = findHostActivity() ?: return
        windowState?.let { state ->
            activity.requestedOrientation = state.requestedOrientation
            val decorView = activity.window.decorView
            val insetsController = WindowCompat.getInsetsController(activity.window, decorView)
            insetsController.systemBarsBehavior = state.systemBarsBehavior
            if (state.statusBarsVisible) {
                insetsController.show(WindowInsetsCompat.Type.statusBars())
            } else {
                insetsController.hide(WindowInsetsCompat.Type.statusBars())
            }
            if (state.navigationBarsVisible) {
                insetsController.show(WindowInsetsCompat.Type.navigationBars())
            } else {
                insetsController.hide(WindowInsetsCompat.Type.navigationBars())
            }
        }
    }

    private fun showFullscreenCustomView(
        view: View,
        callback: WebChromeClient.CustomViewCallback
    ) {
        val activity = findHostActivity()
        val decorView = activity?.window?.decorView as? ViewGroup
        if (activity == null || decorView == null || fullscreenCustomView != null) {
            callback.onCustomViewHidden()
            return
        }

        val insets = decorView.rootWindowInsets?.let {
            WindowInsetsCompat.toWindowInsetsCompat(it)
        }
        val insetsController = WindowCompat.getInsetsController(activity.window, decorView)
        fullscreenWindowState = FullscreenWindowState(
            requestedOrientation = activity.requestedOrientation,
            statusBarsVisible = insets?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true,
            navigationBarsVisible = insets?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true,
            systemBarsBehavior = insetsController.systemBarsBehavior
        )
        fullscreenCustomView = view
        fullscreenCallback = callback
        isFullscreen = true

        (view.parent as? ViewGroup)?.removeView(view)
        decorView.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun findHostActivity(): Activity? {
        var context = contextWrapper?.baseContext ?: return null
        while (context is ContextWrapper) {
            if (context is Activity) return context
            context = context.baseContext
        }
        return context as? Activity
    }

    private fun evaluateJs(script: String) {
        webView?.post {
            webView?.evaluateJavascript(script, null)
        }
    }

    private data class FullscreenWindowState(
        val requestedOrientation: Int,
        val statusBarsVisible: Boolean,
        val navigationBarsVisible: Boolean,
        val systemBarsBehavior: Int
    )

    private inner class PlayerJsBridge {
        @JavascriptInterface
        fun onReady() {
            webView?.post {
                isPlayerReady = true
                onReadyCallback()
                pendingVideo?.let { (vid, start) ->
                    pendingVideo = null
                    loadVideo(vid, start)
                }
            }
        }

        @JavascriptInterface
        fun onStateChange(state: Int) {
            webView?.post {
                onStateChangeCallback(state)
            }
        }

        @JavascriptInterface
        fun onTimeUpdate(seconds: Float) {
            webView?.post {
                onTimeUpdateCallback(seconds)
            }
        }

        @JavascriptInterface
        fun onError(code: Int) {
            webView?.post {
                onErrorCallback(code)
            }
        }
    }

    companion object {
        private const val PLAYER_ORIGIN = "https://appassets.androidplatform.net"

        const val STATE_UNSTARTED = -1
        const val STATE_ENDED = 0
        const val STATE_PLAYING = 1
        const val STATE_PAUSED = 2
        const val STATE_BUFFERING = 3
        const val STATE_CUED = 5

        private const val PLAYER_HTML = """
<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<style>
  html, body {
    margin: 0;
    padding: 0;
    width: 100%;
    height: 100%;
    background-color: #000000;
    overflow: hidden;
  }
  #player {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
  }
</style>
</head>
<body>
<div id="player"></div>
<script src="https://www.youtube.com/iframe_api"></script>
<script>
  var player = null;
  var isReady = false;
  var pendingLoad = null;
  var pendingSeek = 0;
  var appliedSeek = true;
  var timeTimer = null;

  function onYouTubeIframeAPIReady() {
    player = new YT.Player('player', {
      width: '100%',
      height: '100%',
      playerVars: {
        playsinline: 1,
        autoplay: 1,
        rel: 0,
        fs: 1,
        modestbranding: 1,
        origin: '$PLAYER_ORIGIN'
      },
      events: {
        onReady: function() {
          isReady = true;
          if (window.AndroidBridge) window.AndroidBridge.onReady();
          if (pendingLoad) {
            var item = pendingLoad;
            pendingLoad = null;
            window.ytLoadVideo(item.id, item.start);
          }
        },
        onStateChange: function(event) {
          if (!appliedSeek && pendingSeek > 0 && (event.data === 5 || event.data === 1)) {
            appliedSeek = true;
            if (typeof player.seekTo === 'function') player.seekTo(pendingSeek, true);
            if (event.data === 5 && typeof player.playVideo === 'function') player.playVideo();
          }
          if (event.data === 1) {
            clearInterval(timeTimer);
            timeTimer = setInterval(window.ytEmitCurrentTime, 2000);
          } else {
            clearInterval(timeTimer);
            window.ytEmitCurrentTime();
          }
          if (window.AndroidBridge) window.AndroidBridge.onStateChange(event.data);
        },
        onError: function(event) {
          clearInterval(timeTimer);
          if (window.AndroidBridge) window.AndroidBridge.onError(event.data || -1);
        }
      }
    });
  }

  window.ytLoadVideo = function(videoId, startSeconds) {
    if (!isReady || !player || typeof player.loadVideoById !== 'function') {
      pendingLoad = { id: videoId, start: startSeconds || 0 };
      return;
    }
    pendingSeek = startSeconds || 0;
    appliedSeek = pendingSeek <= 0;
    player.loadVideoById({
      videoId: videoId,
      startSeconds: pendingSeek
    });
  };

  window.ytPlay = function() {
    if (isReady && player && typeof player.playVideo === 'function') {
      player.playVideo();
    }
  };

  window.ytPause = function() {
    if (isReady && player && typeof player.pauseVideo === 'function') {
      player.pauseVideo();
      window.ytEmitCurrentTime();
    }
  };

  window.ytStop = function() {
    clearInterval(timeTimer);
    if (isReady && player && typeof player.stopVideo === 'function') {
      player.stopVideo();
    }
  };

  window.ytEmitCurrentTime = function() {
    if (isReady && player && typeof player.getCurrentTime === 'function') {
      var t = player.getCurrentTime();
      if (typeof t === 'number' && !isNaN(t) && t >= 0 && window.AndroidBridge) {
        window.AndroidBridge.onTimeUpdate(t);
      }
    }
  };
</script>
</body>
</html>
"""
    }
}

@Composable
fun YouTubeWebPlayer(
    controller: YouTubePlayerController,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(androidx.compose.ui.graphics.Color.Black)
    ) {
        AndroidView(
            factory = { ctx -> controller.getOrCreateWebView(ctx) },
            modifier = Modifier.fillMaxSize()
        )
    }
}
