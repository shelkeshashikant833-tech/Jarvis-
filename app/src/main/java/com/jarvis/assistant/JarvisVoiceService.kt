package com.jarvis.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private class ApiEx(val code: Int, msg: String) : Exception(msg)

// "जार्विस ..." म्हटल्यावर फोन लॉक असतानाही ऐकून काम करणारी सेवा
class JarvisVoiceService : Service(), TextToSpeech.OnInitListener {

    companion object {
        @Volatile var paused = false   // HUD स्क्रीन उघडी असताना सेवा थांबते (माइक एकच)
    }

    private val h = Handler(Looper.getMainLooper())
    private var rec: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var running = false
    private var speaking = false
    private var awaiting = false
    private var awaitUntil = 0L
    private var muted = false
    private lateinit var audio: AudioManager

    private val wake = Regex("jarvis|jarwis|zarvis|जार्विस|जार्वीस|जर्विस|जर्वीस|जारविस|जारवीस|जरवीस|जार्विज|जारविज")
    private val loopRun = Runnable { tick() }

    private fun prefs() = getSharedPreferences("jarvis", Context.MODE_PRIVATE)
    private fun lang() = prefs().getString("lang", "mr-IN") ?: "mr-IN"
    private fun idx() = when (lang()) { "mr-IN" -> 0; "hi-IN" -> 1; else -> 2 }
    private fun t(mr: String, hi: String, en: String) = when (idx()) { 0 -> mr; 1 -> hi; else -> en }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { h.post { speaking = false; schedule(300) } }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { h.post { speaking = false; schedule(300) } }
            })
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            prefs().edit().putBoolean("wake", false).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startFg()
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            schedule(0)
        }
        return START_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("jarvis", "Jarvis", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, JarvisVoiceService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "jarvis") else Notification.Builder(this)
        b.setContentTitle("Jarvis ऐकत आहे")
            .setContentText("\"जार्विस\" म्हणा, मग आदेश द्या")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
        val n = b.build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(7, n)
    }

    override fun onDestroy() {
        running = false
        h.removeCallbacks(loopRun)
        stopRec()
        unmute()
        tts?.shutdown()
        super.onDestroy()
    }

    // ---------------- ऐकण्याचा लूप ----------------
    private fun schedule(d: Long) {
        h.removeCallbacks(loopRun)
        h.postDelayed(loopRun, d)
    }

    private fun tick() {
        if (!running) return
        if (paused || speaking) {
            stopRec()
            unmute()
            schedule(700)
            return
        }
        startRec()
    }

    private fun mute() {
        if (!muted) {
            try { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0); muted = true } catch (e: Exception) {}
        }
    }

    private fun unmute() {
        if (muted) {
            try { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0) } catch (e: Exception) {}
            muted = false
        }
    }

    private fun stopRec() {
        rec?.let {
            try { it.cancel() } catch (e: Exception) {}
            it.destroy()
        }
        rec = null
    }

    private fun startRec() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            schedule(5000)
            return
        }
        stopRec()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                val d = when (error) {
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 2500L
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> 10000L
                    else -> 400L
                }
                schedule(d)
            }
            override fun onResults(results: Bundle?) {
                val txt = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                onHeard(txt)
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang())
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }
        mute()   // सुरुवातीचा बीप ऐकू येऊ नये म्हणून
        r.startListening(i)
    }

    private fun onHeard(text: String) {
        val q = text.lowercase(Locale.ROOT)
        var cmd: String? = null
        val m = wake.find(q)
        if (m != null) cmd = q.substring(m.range.last + 1).trim()
        else if (awaiting && System.currentTimeMillis() < awaitUntil) cmd = q.trim()
        awaiting = false
        if (cmd == null) {
            schedule(200)
            return
        }
        if (cmd.isEmpty()) {
            awaiting = true
            awaitUntil = System.currentTimeMillis() + 9000
            say(t("हो, सांगा", "हाँ, बोलिए", "Yes, tell me"))
            return
        }
        handle(cmd)
    }

    private fun say(text: String) {
        val clean = text.replace(Regex("https?://\\S+"), "").replace(Regex("[*#`_>~|]"), " ")
            .replace(Regex("\\s+"), " ").trim().take(3500)
        val e = tts
        if (!ttsReady || e == null || clean.isEmpty()) {
            schedule(300)
            return
        }
        stopRec()
        unmute()
        speaking = true
        e.setLanguage(Locale.forLanguageTag(lang()))
        e.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "v" + System.nanoTime())
    }

    // ---------------- आदेश ----------------
    private fun handle(raw: String) {
        val q = raw.lowercase(Locale.ROOT)
        fun has(vararg w: String) = w.any { q.contains(it) }

        if (has("टायमर", "टाइमर", "timer")) {
            val m = Regex("(\\d+)\\s*(मिनिट|मिनट|minute|min|सेकंद|सेकेंड|second|sec|तास|घंटा|घंटे|hour)").find(q)
            if (m != null) {
                val n = m.groupValues[1].toInt()
                val u = m.groupValues[2]
                val s = when {
                    u.startsWith("सेक") || u.startsWith("sec") -> n
                    u.startsWith("तास") || u.startsWith("घं") || u.startsWith("hour") -> n * 3600
                    else -> n * 60
                }
                say(if (Util.timer(this, s)) t("टायमर सुरू केला", "टाइमर शुरू कर दिया", "Timer started")
                    else t("टायमर लावता आला नाही", "टाइमर नहीं लग सका", "Could not set the timer"))
                return
            }
        }

        if (has("अलार्म", "alarm")) {
            var hr = -1
            var mi = 0
            val r1 = Regex("(\\d{1,2})[:.](\\d{2})").find(q)
            if (r1 != null) {
                hr = r1.groupValues[1].toInt()
                mi = r1.groupValues[2].toInt()
            } else {
                val r2 = Regex("(\\d{1,2})\\s*(am|pm|वाजता|वाजे|बजे)").find(q)
                if (r2 != null) hr = r2.groupValues[1].toInt()
            }
            if (hr in 0..23 && mi in 0..59) {
                if (has("pm", "p.m", "संध्याकाळ", "रात्री", "दुपारी", "शाम", "रात", "दोपहर", "evening", "night", "afternoon") && hr in 1..11) hr += 12
                say(if (Util.alarm(this, hr, mi)) t("अलार्म लावला", "अलार्म लगा दिया", "Alarm set")
                    else t("अलार्म लावता आला नाही", "अलार्म नहीं लग सका", "Could not set the alarm"))
            } else {
                say(t("किती वाजताचा अलार्म लावू?", "कितने बजे का अलार्म लगाऊं?", "What time should I set the alarm for?"))
            }
            return
        }

        if (has("कॉल", "call", "फोन लावा", "फोन कर", "dial")) {
            val num = Regex("\\+?\\d[\\d\\s-]{5,}\\d").find(q)?.value?.replace(Regex("[\\s-]"), "")
            val name = Util.strip(
                q, listOf("कॉल", "call", "फोन", "dial", "jarvis", "जार्विस"),
                setOf("to", "the", "लावा", "लाव", "कर", "करा", "करो", "लगाओ", "ला", "ना", "ना.", "मला", "mala", "please")
            )
            val target = num ?: Util.contactNumber(this, name)
            if (target != null) {
                say(if (Util.call(this, target)) t("कॉल करतो", "कॉल कर रहा हूँ", "Calling")
                    else t("कॉल लावता आला नाही", "कॉल नहीं लग सका", "Could not place the call"))
            } else {
                say(t("हा संपर्क सापडला नाही", "यह संपर्क नहीं मिला", "I could not find that contact"))
            }
            return
        }

        if (has("टॉर्च", "torch", "flashlight", "फ्लॅशलाइट", "फ्लैशलाइट")) {
            val on = !has("बंद", "off", "band")
            say(if (Util.torch(this, on)) (if (on) t("टॉर्च चालू केला", "टॉर्च चालू किया", "Flashlight on") else t("टॉर्च बंद केला", "टॉर्च बंद किया", "Flashlight off"))
                else t("टॉर्च चालवता आला नाही", "टॉर्च नहीं चल सका", "Could not control the flashlight"))
            return
        }

        val openWords = has("उघड", "ओपन", "open", "खोल", "launch", "सुरू कर", "सुरु कर", "चालू कर", "start ")
        if (openWords) {
            val a = Util.openApp(this, q)
            if (a.isNotEmpty()) {
                say(t("$a उघडतो", "$a खोल रहा हूँ", "Opening $a"))
                return
            }
        }

        if (has("youtube", "यूट्यूब", "युट्यूब", "यु ट्यूब")) {
            val rest = Util.strip(
                q, listOf("youtube", "यूट्यूब", "युट्यूब", "वर", "पर"),
                setOf("play", "open", "search", "on", "यु", "ट्यूब", "लावा", "लाव", "चालू", "सुरू", "करा", "उघडा", "शोधा", "चला", "चलाओ", "खोलो", "कर")
            )
            val ok = if (rest.isEmpty()) Util.view(this, "https://www.youtube.com")
                else Util.view(this, "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(rest, "UTF-8"))
            say(if (ok) t("YouTube उघडतो", "YouTube खोल रहा हूँ", "Opening YouTube") else t("YouTube उघडता आलं नाही", "YouTube नहीं खुल सका", "Could not open YouTube"))
            return
        }

        if (has("सर्च", "search", "शोध", "गुगल", "google")) {
            val s = Util.strip(
                q, listOf("सर्च", "search", "शोध", "गुगल", "google"),
                setOf("for", "on", "the", "a", "about", "करा", "कर", "वर", "पर", "मला", "करो", "mala", "karo")
            )
            if (s.isNotEmpty()) {
                Util.view(this, "https://www.google.com/search?q=" + java.net.URLEncoder.encode(s, "UTF-8"))
                say(t("गुगलवर शोधतो", "गूगल पर खोज रहा हूँ", "Searching Google"))
                return
            }
        }

        if (has("नेव्हिगेट", "नेविगेट", "navigate", "directions", "नकाशा", "रस्ता", "maps")) {
            val d = Util.strip(
                q, listOf("नेव्हिगेट", "नेविगेट", "navigate", "directions", "नकाशा", "रस्ता", "maps"),
                setOf("to", "go", "show", "me", "the", "for", "get", "ला", "चा", "चे", "ची", "कडे", "मला", "दाखवा", "जायचं", "जायचे", "साठी", "का", "को", "दिखाओ", "जाना", "है")
            )
            if (d.isNotEmpty()) {
                Util.view(this, "https://www.google.com/maps/search/?api=1&query=" + java.net.URLEncoder.encode(d, "UTF-8"))
                say(t("नकाशावर $d शोधतो", "मैप्स में $d खोज रहा हूँ", "Searching $d on maps"))
                return
            }
        }

        if (has("किती वाजले", "वेळ काय", "what time", "कितने बजे", "समय क्या", "टाइम क्या")) {
            val f = SimpleDateFormat("hh:mm a", Locale.ENGLISH).format(Date())
            say(t("आत्ता वेळ $f आहे", "अभी समय $f है", "It is $f"))
            return
        }

        // बाकी सर्व प्रश्न AI ला विचारतो
        Thread {
            val a = askAi(raw)
            h.post { say(a) }
        }.start()
    }

    // ---------------- AI (Gemini / Anthropic / OpenAI) ----------------
    private fun askAi(text: String): String {
        val key = prefs().getString("key", "") ?: ""
        if (key.isBlank()) return t("API key सेट केलेली नाही", "API key सेट नहीं है", "API key is not set")
        val sys = "You are JARVIS, a fast, friendly personal voice assistant. Reply in the same language the user speaks " +
            "(Marathi, Hindi or English). Answers are spoken aloud: keep them to 1-3 short sentences, no markdown, no lists, no links. " +
            "Use web search for anything current. Current date and time: " + Date().toString()
        return try {
            when {
                key.startsWith("sk-ant-") -> {
                    val hd = mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01")
                    var last: ApiEx? = null
                    for (search in listOf(true, false)) {
                        try {
                            val b = JSONObject().put("model", "claude-haiku-4-5").put("max_tokens", 600).put("system", sys)
                                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", text)))
                            if (search) b.put("tools", JSONArray().put(JSONObject().put("type", "web_search_20250305").put("name", "web_search").put("max_uses", 2)))
                            val j = post("https://api.anthropic.com/v1/messages", hd, b)
                            val c = j.getJSONArray("content")
                            val sb = StringBuilder()
                            for (k in 0 until c.length()) {
                                val o = c.getJSONObject(k)
                                if (o.optString("type") == "text") sb.append(o.optString("text"))
                            }
                            return sb.toString().trim()
                        } catch (e: ApiEx) { last = e }
                    }
                    throw last!!
                }
                key.startsWith("sk-") -> {
                    val hd = mapOf("Authorization" to "Bearer $key")
                    val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", sys))
                        .put(JSONObject().put("role", "user").put("content", text))
                    var last: ApiEx? = null
                    for (model in listOf("gpt-4o-mini-search-preview", "gpt-4o-mini")) {
                        try {
                            val j = post("https://api.openai.com/v1/chat/completions", hd, JSONObject().put("model", model).put("messages", msgs))
                            return j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
                        } catch (e: ApiEx) { last = e }
                    }
                    throw last!!
                }
                else -> {
                    val hd = mapOf("x-goog-api-key" to key)
                    val models = listOf(prefs().getString("model", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite",
                        "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.8-flash").distinct()
                    var last: ApiEx? = null
                    for (model in models) {
                        for (search in listOf(true, false)) {
                            try {
                                val b = JSONObject()
                                    .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
                                    .put("contents", JSONArray().put(JSONObject().put("role", "user")
                                        .put("parts", JSONArray().put(JSONObject().put("text", text)))))
                                if (search) b.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                                val j = post("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent", hd, b)
                                val parts = j.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                                val sb = StringBuilder()
                                for (k in 0 until parts.length()) sb.append(parts.getJSONObject(k).optString("text"))
                                return sb.toString().trim()
                            } catch (e: ApiEx) { last = e }
                        }
                    }
                    throw last!!
                }
            }
        } catch (e: ApiEx) {
            if (e.code == 429) t("मर्यादा संपली आहे, थोड्या वेळाने प्रयत्न करा", "सीमा खत्म हो गई, थोड़ी देर बाद कोशिश करें", "Quota exceeded, try again later")
            else t("AI कडून उत्तर मिळाले नाही", "AI से जवाब नहीं मिला", "No answer from the AI")
        } catch (e: Exception) {
            t("इंटरनेट किंवा AI मध्ये अडचण आहे", "इंटरनेट या AI में दिक्कत है", "Network or AI problem")
        }
    }

    private fun post(url: String, headers: Map<String, String>, body: JSONObject): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 20000
        c.readTimeout = 60000
        c.doOutput = true
        c.setRequestProperty("content-type", "application/json")
        for ((k, v) in headers) c.setRequestProperty(k, v)
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw ApiEx(code, txt.take(200))
        return JSONObject(txt)
    }
}
