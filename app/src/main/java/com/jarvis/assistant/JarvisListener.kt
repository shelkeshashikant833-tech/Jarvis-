package com.jarvis.assistant

import android.Manifest
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import android.telephony.TelephonyManager
import java.util.Locale

// App बंद असतानाही चालतो: येणारे कॉल आणि मेसेज (WhatsApp, SMS, Telegram...) बोलून सांगतो.
class JarvisListener : NotificationListenerService(), TextToSpeech.OnInitListener {

    private val h = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val pending = mutableListOf<String>()
    private var lastKey = ""
    private var lastCallAt = 0L
    private var callScheduled = false
    private var pendingName: String? = null
    private var registered = false

    private val chatApps = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "com.instagram.android",
        "com.facebook.orca", "com.google.android.apps.messaging", "com.samsung.android.messaging",
        "com.android.mms", "org.thoughtcrime.securesms"
    )

    private val phoneReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getStringExtra(TelephonyManager.EXTRA_STATE) == TelephonyManager.EXTRA_STATE_RINGING) {
                @Suppress("DEPRECATION")
                val num = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                scheduleCall(if (num.isNullOrBlank()) null else (contactName(num) ?: num))
            }
        }
    }

    private fun prefs() = getSharedPreferences("jarvis", Context.MODE_PRIVATE)
    private fun lang() = prefs().getString("lang", "mr-IN") ?: "mr-IN"
    private fun idx() = when (lang()) { "mr-IN" -> 0; "hi-IN" -> 1; else -> 2 }

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            pending.toList().forEach { say(it) }
            pending.clear()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        if (!registered) {
            val f = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(phoneReceiver, f, Context.RECEIVER_EXPORTED)
            else registerReceiver(phoneReceiver, f)
            registered = true
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (registered) {
            try { unregisterReceiver(phoneReceiver) } catch (e: Exception) {}
            registered = false
        }
    }

    override fun onDestroy() {
        if (registered) {
            try { unregisterReceiver(phoneReceiver) } catch (e: Exception) {}
            registered = false
        }
        tts?.shutdown()
        super.onDestroy()
    }

    private fun contactName(num: String): String? {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num))
            contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) return it.getString(0)
            }
        } catch (e: Exception) {}
        return null
    }

    // एकाच कॉलसाठी दोन-तीन सूचना येतात; थोडं थांबून एकदाच सांगतो
    private fun scheduleCall(name: String?) {
        if (!prefs().getBoolean("alerts", true)) return
        if (name != null) pendingName = name
        if (callScheduled) return
        callScheduled = true
        h.postDelayed({
            callScheduled = false
            val n = pendingName
            pendingName = null
            val now = System.currentTimeMillis()
            if (now - lastCallAt < 8000) return@postDelayed
            lastCallAt = now
            say(
                when (idx()) {
                    0 -> if (n == null) "तुम्हाला कॉल येत आहे" else "तुम्हाला $n चा कॉल येत आहे"
                    1 -> if (n == null) "आपको कॉल आ रहा है" else "$n का कॉल आ रहा है"
                    else -> if (n == null) "Incoming call" else "Incoming call from $n"
                }
            )
        }, 900)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!prefs().getBoolean("alerts", true)) return
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return

        if (n.category == Notification.CATEGORY_CALL) {
            if (n.fullScreenIntent != null) {
                scheduleCall(n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            }
            return
        }
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        val isMsg = n.category == Notification.CATEGORY_MESSAGE || sbn.packageName in chatApps
        if (!isMsg) return

        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (ex.getCharSequence(Notification.EXTRA_TEXT) ?: ex.getCharSequence(Notification.EXTRA_BIG_TEXT))
            ?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return
        val key = sbn.packageName + "|" + title + "|" + text
        if (key == lastKey) return
        lastKey = key

        val body = text.take(160)
        say(
            when (idx()) {
                0 -> if (title.isEmpty()) "नवीन संदेश आला: $body" else "$title कडून संदेश आला: $body"
                1 -> if (title.isEmpty()) "नया संदेश आया: $body" else "$title का संदेश आया: $body"
                else -> if (title.isEmpty()) "New message: $body" else "Message from $title: $body"
            }
        )
    }

    private fun say(text: String) {
        val e = tts
        if (!ttsReady || e == null) {
            pending.add(text)
            return
        }
        e.setLanguage(Locale.forLanguageTag(lang()))
        e.speak(text, TextToSpeech.QUEUE_ADD, null, "jarvis" + System.nanoTime())
    }
}
