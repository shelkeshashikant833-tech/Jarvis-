package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private val clapThreshold = 10000   // टाळी संवेदनशीलता (कमी = जास्त संवेदनशील)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var web: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var pendingMic: (() -> Unit)? = null
    private var pendingDeny = ""
    @Volatile private var clapRunning = false
    @Volatile private var clapGen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        setContentView(web)
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.setAllowFileAccess(true)
        s.setAllowFileAccessFromFileURLs(true)
        s.setAllowUniversalAccessFromFileURLs(true)
        s.setMediaPlaybackRequiresUserGesture(false)
        s.setSupportZoom(false)
        s.setTextZoom(100)
        s.setLoadWithOverviewMode(false)
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(), "Android")
        tts = TextToSpeech(this, this)
        immersive()
        web.loadUrl("file:///android_asset/index.html")
    }

    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    private fun js(code: String) {
        runOnUiThread { web.evaluateJavascript(code, null) }
    }

    // ---------------- माइक परवानगी ----------------
    private fun withMic(deny: String, then: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            then()
        } else {
            pendingMic = then
            pendingDeny = deny
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startWake()
            return
        }
        if (requestCode == 3) {
            if (!hasAccess()) startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return
        }
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (ok) pendingMic?.invoke() else js(pendingDeny)
        pendingMic = null
    }

    // ---------------- TTS ----------------
    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    js("window.nativeSpeakDone&&nativeSpeakDone()")
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    js("window.nativeSpeakDone&&nativeSpeakDone()")
                }
                override fun onStop(utteranceId: String?, interrupted: Boolean) {}
            })
        }
    }

    private fun doSpeak(text: String, lang: String) {
        val e = tts
        if (!ttsReady || e == null) {
            js("window.nativeSpeakDone&&nativeSpeakDone()")
            return
        }
        e.setLanguage(Locale.forLanguageTag(lang))
        e.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis")
    }

    // ---------------- बोललेलं ऐकणं ----------------
    private fun startListen(lang: String) {
        withMic("window.nativeError&&nativeError('permission')") {
            clapRunning = false
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                dialogListen(lang)
                return@withMic
            }
            recognizer?.destroy()
            val r = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer = r
            r.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { js("window.nativeListenStart&&nativeListenStart()") }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { js("window.nativeListenEnd&&nativeListenEnd()") }
                override fun onError(error: Int) {
                    if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) js("window.nativeError&&nativeError('6')")
                    else dialogListen(lang)   // दुसरी चूक आली तर Google चं बोलण्याचं डायलॉग उघडतो
                }
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!text.isNullOrBlank()) js("window.nativeResult&&nativeResult(" + JSONObject.quote(text) + ")")
                    else js("window.nativeError&&nativeError('empty')")
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            }
            r.startListening(i)
        }
    }

    // ---------------- टाळी ओळख ----------------
    private fun beginClap() {
        withMic("window.nativeClapDenied&&nativeClapDenied()") {
            clapGen++
            val gen = clapGen
            clapRunning = true
            Thread {
                val rate = 16000
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                var rec: AudioRecord? = null
                try {
                    if (minBuf > 0) {
                        rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                    }
                } catch (e: Exception) {
                    rec = null
                }
                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec?.release()
                    if (gen == clapGen && clapRunning) main.postDelayed({ if (gen == clapGen) beginClap() }, 1000)
                    return@Thread
                }
                val buf = ShortArray(512)
                var lastClap = 0L
                var armed = true
                rec.startRecording()
                while (clapRunning && gen == clapGen) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var peak = 0
                    for (k in 0 until n) {
                        val v = abs(buf[k].toInt())
                        if (v > peak) peak = v
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (peak > clapThreshold) {
                        if (armed) {
                            armed = false
                            if (lastClap != 0L && now - lastClap in 150..900) {
                                clapRunning = false
                                js("window.nativeClap&&nativeClap()")
                            } else {
                                lastClap = now
                            }
                        }
                    } else if (peak < clapThreshold / 3) {
                        armed = true
                    }
                }
                try { rec.stop() } catch (e: Exception) {}
                rec.release()
            }.start()
        }
    }

    // ---------------- Google चं बोलण्याचं डायलॉग (पर्यायी मार्ग) ----------------
    private fun dialogListen(lang: String) {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Jarvis…")
        }
        try {
            startActivityForResult(i, 77)
        } catch (e: Exception) {
            js("window.nativeError&&nativeError('nodialog')")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 77) {
            val t = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (resultCode == RESULT_OK && !t.isNullOrBlank()) js("window.nativeResult&&nativeResult(" + JSONObject.quote(t) + ")")
            else js("window.nativeError&&nativeError('cancel')")
        }
    }

    // ---------------- कोणतंही app उघडणं ----------------
    private val appAliases = listOf(
        Pair(listOf("whatsapp", "व्हॉट्स", "व्हाट्स", "वॉट्स", "वाट्स"), "com.whatsapp"),
        Pair(listOf("youtube", "यूट्यूब", "युट्यूब", "यु ट्यूब"), "com.google.android.youtube"),
        Pair(listOf("instagram", "इंस्टा", "इन्स्टा"), "com.instagram.android"),
        Pair(listOf("facebook", "फेसबुक"), "com.facebook.katana"),
        Pair(listOf("telegram", "टेलिग्राम", "टेलीग्राम"), "org.telegram.messenger"),
        Pair(listOf("chrome", "क्रोम"), "com.android.chrome"),
        Pair(listOf("gmail", "जीमेल"), "com.google.android.gm"),
        Pair(listOf("maps", "मॅप", "मैप", "नकाशा"), "com.google.android.apps.maps"),
        Pair(listOf("play store", "प्ले स्टोअर", "प्ले स्टोर"), "com.android.vending"),
        Pair(listOf("spotify", "स्पॉटिफाय"), "com.spotify.music"),
        Pair(listOf("snapchat", "स्नॅपचॅट"), "com.snapchat.android")
    )

    private fun openApp(spoken: String): String {
        val q = spoken.lowercase(Locale.ROOT)
        for ((keys, pkg) in appAliases) {
            if (keys.any { q.contains(it) }) {
                val i = packageManager.getLaunchIntentForPackage(pkg)
                if (i != null && launch(i)) return keys[0]
            }
        }
        if (q.contains("camera") || q.contains("कॅमेरा") || q.contains("कैमरा")) {
            if (launch(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))) return "Camera"
        }
        if (q.contains("settings") || q.contains("सेटिंग")) {
            if (launch(Intent(Settings.ACTION_SETTINGS))) return "Settings"
        }
        // फोनमध्ये इन्स्टॉल केलेल्या सर्व app च्या नावांमधून शोधतो
        val pm = packageManager
        val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        var best: ResolveInfo? = null
        var bestLen = 0
        for (r in list) {
            val label = r.loadLabel(pm).toString().lowercase(Locale.ROOT)
            if (label.length >= 3 && q.contains(label) && label.length > bestLen) {
                best = r
                bestLen = label.length
            }
        }
        if (best != null) {
            val i = pm.getLaunchIntentForPackage(best.activityInfo.packageName)
            if (i != null && launch(i)) return best.loadLabel(pm).toString()
        }
        return ""
    }

    // ---------------- कॉल / मेसेज सांगण्याची सेटिंग ----------------
    private fun prefs() = getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    private fun hasAccess(): Boolean =
        Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true

    private fun setAlerts(on: Boolean) {
        prefs().edit().putBoolean("alerts", on).apply()
        if (!on) return
        val miss = listOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (miss.isNotEmpty()) requestPermissions(miss.toTypedArray(), 3)
        else if (!hasAccess()) startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    // ---------------- "जार्विस" म्हटल्यावर चालणारी सेवा ----------------
    private fun setWake(on: Boolean) {
        prefs().edit().putBoolean("wake", on).apply()
        if (!on) {
            stopService(Intent(this, JarvisVoiceService::class.java))
            return
        }
        val need = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        val miss = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (miss.isNotEmpty()) requestPermissions(miss.toTypedArray(), 4) else startWake()
    }

    private fun startWake() {
        val i = Intent(this, JarvisVoiceService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
    }

    override fun onPause() {
        super.onPause()
        clapRunning = false   // Android पार्श्वभूमीत माइक बंद करतो
        JarvisVoiceService.paused = false
    }

    override fun onResume() {
        super.onResume()
        JarvisVoiceService.paused = true   // HUD उघडी असताना background सेवा थांबते
        js("window.nativeResume&&nativeResume()")
    }

    override fun onDestroy() {
        clapRunning = false
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun launch(i: Intent): Boolean = try {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i)
        true
    } catch (e: Exception) {
        false
    }

    // ============ HUD (JavaScript) ला दिसणारे फोनचे फंक्शन्स ============
    inner class Bridge {
        @JavascriptInterface fun listen(lang: String) { runOnUiThread { startListen(lang) } }
        @JavascriptInterface fun stopListen() { runOnUiThread { recognizer?.cancel() } }
        @JavascriptInterface fun speak(text: String, lang: String) { runOnUiThread { doSpeak(text, lang) } }
        @JavascriptInterface fun stopSpeak() { runOnUiThread { tts?.stop() } }
        @JavascriptInterface fun startClap() { runOnUiThread { beginClap() } }
        @JavascriptInterface fun stopClap() { clapRunning = false }

        @JavascriptInterface fun beep(n: Int) {
            Thread {
                try {
                    val g = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
                    repeat(n.coerceIn(1, 5)) {
                        g.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
                        Thread.sleep(350)
                    }
                    g.release()
                } catch (e: Exception) {}
            }.start()
        }

        @JavascriptInterface fun timer(secs: Int): Boolean = launch(
            Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        )

        @JavascriptInterface fun alarm(h: Int, m: Int): Boolean = launch(
            Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, h)
                .putExtra(AlarmClock.EXTRA_MINUTES, m)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        )

        @JavascriptInterface fun dial(num: String): Boolean = launch(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num")))
        @JavascriptInterface fun openUrl(u: String): Boolean = launch(Intent(Intent.ACTION_VIEW, Uri.parse(u)))

        @JavascriptInterface fun torch(on: Boolean): Boolean = try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (id == null) false else { cm.setTorchMode(id, on); true }
        } catch (e: Exception) {
            false
        }

        @JavascriptInterface fun battery(): Int =
            (getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
                .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

        @JavascriptInterface fun ram(): Int {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            return (100 - mi.availMem * 100 / mi.totalMem).toInt()
        }

        @JavascriptInterface fun keepScreen(on: Boolean) {
            runOnUiThread {
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        @JavascriptInterface fun openApp(spoken: String): String = this@MainActivity.openApp(spoken)
        @JavascriptInterface fun alertsOn(): Boolean = prefs().getBoolean("alerts", true) && hasAccess()
        @JavascriptInterface fun alerts(on: Boolean) { runOnUiThread { setAlerts(on) } }
        @JavascriptInterface fun setLang(lang: String) { prefs().edit().putString("lang", lang).apply() }

        @JavascriptInterface fun wake(on: Boolean) { runOnUiThread { setWake(on) } }
        @JavascriptInterface fun wakeOn(): Boolean = prefs().getBoolean("wake", false)
        @JavascriptInterface fun setConfig(key: String, model: String, lang: String) {
            prefs().edit().putString("key", key).putString("model", model).putString("lang", lang).apply()
        }

        @JavascriptInterface fun quit() { runOnUiThread { finish() } }
    }
}
