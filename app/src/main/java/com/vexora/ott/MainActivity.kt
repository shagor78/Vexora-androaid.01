package com.vexora.ott

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import com.getcapacitor.BridgeActivity
import com.getcapacitor.CapConfig

class MainActivity : BridgeActivity() {

    private var tvMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        tvMode = detectTvDevice()

        // Configure Capacitor BEFORE super.onCreate() so appendedUserAgentString is applied before WebView loads index.html
        if (tvMode) {
            val baseConfig = CapConfig.loadDefault(this)
            val existingAppended = baseConfig.appendedUserAgentString?.trim().orEmpty()
            val mergedAppended = listOf(existingAppended, "Android TV VEXORA-TV")
                .filter { it.isNotEmpty() }
                .joinToString(" ")
            this.config = CapConfig.Builder(this)
                .setHostname(baseConfig.hostname ?: "localhost")
                .setStartPath(baseConfig.startPath)
                .setAndroidScheme(baseConfig.androidScheme ?: "https")
                .setAllowNavigation(baseConfig.allowNavigation)
                .setAllowMixedContent(true)
                .setBackgroundColor("#0A0A0D")
                .setInitialFocus(true)
                .setAppendedUserAgentString(mergedAppended)
                .create()
        }

        // Register custom native Media3 plugin BEFORE super.onCreate() creates the Capacitor Bridge
        registerPlugin(VexoraNativePlayerPlugin::class.java)
        super.onCreate(savedInstanceState)

        if (tvMode) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        window.decorView.setBackgroundColor(Color.parseColor("#0A0A0D"))

        bridge?.webView?.let { webView ->
            webView.setBackgroundColor(Color.TRANSPARENT)
            webView.settings.mediaPlaybackRequiresUserGesture = false

            if (tvMode) {
                webView.evaluateJavascript("window.__VEXORA_NATIVE_TV__ = true;", null)
            }
        }

        // Route hardware Back button through VEXORA's TV focus/overlay stack before exiting on root '/'
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val webView = bridge?.webView
                if (webView == null) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    return
                }
                webView.evaluateJavascript(
                    "(function(){ return Boolean(window.__vexoraHandleNativeBack && window.__vexoraHandleNativeBack()); })();"
                ) { result ->
                    val handledByWeb = result == "true"
                    if (!handledByWeb) {
                        finish()
                    }
                }
            }
        })
    }

    private fun detectTvDevice(): Boolean {
        val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTelevisionMode =
            uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val hasLeanback =
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        return isTelevisionMode || hasLeanback
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val mappedWebKey = when (event.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP -> "ChannelUp"
                KeyEvent.KEYCODE_CHANNEL_DOWN -> "ChannelDown"
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "MediaPlayPause"
                KeyEvent.KEYCODE_MEDIA_PLAY -> "MediaPlay"
                KeyEvent.KEYCODE_MEDIA_PAUSE -> "MediaPause"
                KeyEvent.KEYCODE_MEDIA_NEXT -> "MediaTrackNext"
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "MediaTrackPrevious"
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "MediaFastForward"
                KeyEvent.KEYCODE_MEDIA_REWIND -> "MediaRewind"
                KeyEvent.KEYCODE_MEDIA_STOP -> "MediaStop"
                KeyEvent.KEYCODE_HOME -> "Home"
                else -> null
            }

            if (mappedWebKey != null) {
                forwardSyntheticKeyToWebView(mappedWebKey, event.keyCode)
                if (mappedWebKey != "Home") {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun forwardSyntheticKeyToWebView(keyName: String, keyCode: Int) {
        val webView = bridge?.webView ?: return
        val escapedKey = keyName.replace("'", "\\'")
        val js = """
            (function() {
              try {
                var target = document.activeElement || window;
                var ev = new KeyboardEvent('keydown', {
                  key: '$escapedKey',
                  code: '$escapedKey',
                  keyCode: $keyCode,
                  which: $keyCode,
                  bubbles: true,
                  cancelable: true
                });
                target.dispatchEvent(ev);
              } catch (e) {}
            })();
        """.trimIndent()
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }
}
