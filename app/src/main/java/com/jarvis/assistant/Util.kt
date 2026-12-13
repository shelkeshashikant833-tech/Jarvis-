package com.jarvis.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import java.util.Locale

// MainActivity शिवाय (app बंद असताना) चालणारी फोनची कामे
object Util {

    fun launch(c: Context, i: Intent): Boolean = try {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        c.startActivity(i)
        true
    } catch (e: Exception) {
        false
    }

    fun view(c: Context, url: String) = launch(c, Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    fun timer(c: Context, secs: Int) = launch(
        c, Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, secs)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
    )

    fun alarm(c: Context, h: Int, m: Int) = launch(
        c, Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h)
            .putExtra(AlarmClock.EXTRA_MINUTES, m)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
    )

    fun torch(c: Context, on: Boolean): Boolean = try {
        val cm = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        if (id == null) false else { cm.setTorchMode(id, on); true }
    } catch (e: Exception) {
        false
    }

    fun strip(q: String, trg: List<String>, stop: Set<String>): String =
        q.split(Regex("\\s+")).filter { t -> t.isNotBlank() && t !in stop && trg.none { t.startsWith(it) } }
            .joinToString(" ")

    // नावावरून फोन नंबर शोधतो (मराठी प्रत्यय "ला/ना" थोडे कापून पुन्हा प्रयत्न करतो)
    fun contactNumber(c: Context, name: String): String? {
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val n0 = name.trim()
        if (n0.length < 2) return null
        for (cut in 0..2) {
            val n = n0.dropLast(cut)
            if (n.length < 2) break
            try {
                c.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                    arrayOf("%$n%"), null
                )?.use { if (it.moveToFirst()) return it.getString(0) }
            } catch (e: Exception) {}
        }
        return null
    }

    fun call(c: Context, num: String): Boolean {
        val direct = c.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        return launch(c, Intent(if (direct) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(num))))
    }

    private val aliases = listOf(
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

    fun openApp(c: Context, spoken: String): String {
        val q = spoken.lowercase(Locale.ROOT)
        val pm = c.packageManager
        for ((keys, pkg) in aliases) {
            if (keys.any { q.contains(it) }) {
                val i = pm.getLaunchIntentForPackage(pkg)
                if (i != null && launch(c, i)) return keys[0]
            }
        }
        if (q.contains("camera") || q.contains("कॅमेरा") || q.contains("कैमरा")) {
            if (launch(c, Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))) return "Camera"
        }
        if (q.contains("settings") || q.contains("सेटिंग")) {
            if (launch(c, Intent(Settings.ACTION_SETTINGS))) return "Settings"
        }
        val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        var bestPkg: String? = null
        var bestLabel = ""
        for (r in list) {
            val label = r.loadLabel(pm).toString()
            if (label.length >= 3 && q.contains(label.lowercase(Locale.ROOT)) && label.length > bestLabel.length) {
                bestLabel = label
                bestPkg = r.activityInfo.packageName
            }
        }
        if (bestPkg != null) {
            val i = pm.getLaunchIntentForPackage(bestPkg)
            if (i != null && launch(c, i)) return bestLabel
        }
        return ""
    }
}
