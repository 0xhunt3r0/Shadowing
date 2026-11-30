package com.shadowing.app

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private var recognizer: SpeechRecognizer? = null
    private var pendingListen = false
    private var pendingWebAudio: PermissionRequest? = null
    private var micBlocked = false
    private var retriedInsufficientPermission = false

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val webAudio = pendingWebAudio
        pendingWebAudio = null
        if (granted) {
            micBlocked = false
            retriedInsufficientPermission = false
            webAudio?.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            if (pendingListen) {
                pendingListen = false
                // Give Android a moment to propagate the grant to the recognition
                // service. Starting straight from the callback can make the service
                // report ERROR_INSUFFICIENT_PERMISSIONS on some devices.
                web.postDelayed({ if (!isFinishing && !isDestroyed) beginRecognition() }, 300)
            }
        } else {
            webAudio?.deny()
            if (pendingListen) {
                pendingListen = false
                // true => the dialog can still be shown next time (user just denied).
                // false => permanently denied, the only recovery is the system settings.
                val canAskAgain = shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                micBlocked = !canAskAgain
                sr("error", if (canAskAgain) "not-allowed" else "permission-blocked")
                sr("end", "")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)

        // Serves the bundled web app from https://appassets.androidplatform.net so YouTube sees a proper https origin.
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    if (!request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                        request.deny()
                        return@runOnUiThread
                    }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    } else {
                        pendingWebAudio?.deny()
                        pendingWebAudio = request
                        askMic.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebAudio == request) pendingWebAudio = null
            }
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.__back ? window.__back() : false") { r ->
            if (r != "true") finish()
        }
    }

    override fun onPause() { super.onPause(); web.onPause() }
    override fun onResume() {
        super.onResume()
        web.onResume()
        // The user may have enabled the mic in system settings and come back.
        if (micBlocked && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            micBlocked = false
            js("window.__micReady && window.__micReady()")
        }
    }
    override fun onDestroy() {
        recognizer?.destroy()
        web.destroy()
        super.onDestroy()
    }

    private fun js(code: String) { web.post { web.evaluateJavascript(code, null) } }
    private fun sr(type: String, text: String) = js("window.__sr('$type', ${JSONObject.quote(text)})")

    // ---- speech recognition (English, 4 s of silence ends it — same settings as the original)
    private fun startListeningInternal() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            micBlocked = false
            beginRecognition()
            return
        }
        // Always ask the system first. If the permission is permanently denied the
        // dialog is skipped and the callback returns false, which then reports the
        // blocked state to the web app.
        pendingListen = true
        askMic.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun openMicSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        })
    }

    private fun newRecognizer(): SpeechRecognizer? {
        // Flags 0: some OEM recognition services do not declare CATEGORY_DEFAULT, so
        // MATCH_DEFAULT_ONLY can hide them and leave the app reporting "unavailable".
        val services = packageManager.queryIntentServices(
            Intent(RecognitionService.SERVICE_INTERFACE), 0
        )
        val chosen = services.maxByOrNull { info ->
            when (info.serviceInfo?.packageName) {
                "com.google.android.googlequicksearchbox" -> 3
                "com.google.android.tts" -> 2
                else -> if (info.serviceInfo?.packageName?.startsWith("com.google.") == true) 1 else 0
            }
        }?.serviceInfo
        if (chosen != null) {
            try {
                return SpeechRecognizer.createSpeechRecognizer(this, ComponentName(chosen.packageName, chosen.name))
            } catch (_: Exception) {
                // fall through to the system default below
            }
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return null
        return try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (_: Exception) {
            null
        }
    }

    private fun beginRecognition() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            sr("error", "not-allowed"); sr("end", ""); return
        }
        val r = newRecognizer()
        if (r == null) {
            sr("error", "service-not-allowed"); sr("end", ""); return
        }
        recognizer?.destroy()
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) {
                // One retry: right after a fresh grant the recognizer may still see
                // the old permission state and fail with INSUFFICIENT_PERMISSIONS.
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS &&
                    !retriedInsufficientPermission &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                ) {
                    retriedInsufficientPermission = true
                    recognizer?.destroy()
                    recognizer = null
                    web.postDelayed({ if (!isFinishing && !isDestroyed) beginRecognition() }, 500)
                    return
                }
                retriedInsufficientPermission = false
                val code = when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "not-allowed"
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no-speech"
                    SpeechRecognizer.ERROR_AUDIO -> "audio-capture"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "busy"
                    SpeechRecognizer.ERROR_CLIENT -> "client"
                    else -> "network"
                }
                sr("error", code); sr("end", "")
            }
            override fun onResults(results: Bundle?) {
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                sr("final", t); sr("end", "")
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                sr("partial", t)
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4000L)
        }
        try {
            r.startListening(intent)
        } catch (e: SecurityException) {
            sr("error", "not-allowed"); sr("end", "")
        }
    }

    /** Methods the web app calls through window.Android */
    inner class Bridge {
        private fun reply(id: Int, json: String) = js("window.__native($id, ${JSONObject.quote(json)})")

        @JavascriptInterface fun transcript(id: Int, videoId: String) {
            thread { reply(id, Transcript.fetchJson(videoId)) }
        }
        @JavascriptInterface fun translate(id: Int, tl: String, linesJson: String) {
            thread { reply(id, Transcript.translateJson(tl, linesJson)) }
        }
        @JavascriptInterface fun startListening() { runOnUiThread { startListeningInternal() } }
        @JavascriptInterface fun stopListening() { runOnUiThread { recognizer?.stopListening() } }
        @JavascriptInterface fun cancelListening() { runOnUiThread { recognizer?.cancel() } }
        @JavascriptInterface fun openMicSettings() { runOnUiThread { this@MainActivity.openMicSettings() } }
    }
}
