package com.example.voice

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private val perms = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        val info = TextView(this).apply {
            text = "குரல் உதவியாளர்"
            textSize = 22f
        }
        val start = Button(this).apply { text = "தொடங்கு" }
        val stop = Button(this).apply { text = "நிறுத்து" }
        val notif = Button(this).apply { text = "செய்தி அணுகல் (Notification access)" }
        val appInfo = Button(this).apply { text = "ஆப் தகவல் (App info)" }

        start.setOnClickListener { startVoice() }
        stop.setOnClickListener { stopService(Intent(this, VoiceService::class.java)) }
        notif.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        appInfo.setOnClickListener {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }

        layout.addView(info)
        layout.addView(start)
        layout.addView(stop)
        layout.addView(notif)
        layout.addView(appInfo)
        setContentView(layout)
    }

    private fun startVoice() {
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        startForegroundService(Intent(this, VoiceService::class.java))
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) startVoice()
    }
}

// one saved notification: kind is whatsapp, sms, email or missed
data class Item(val kind: String, val from: String, val text: String)

// keeps notifications that arrived until they are read aloud
object MessageStore {
    private val unread = ArrayList<Item>()
    private val seen = LinkedHashSet<String>()

    @Volatile
    var listener: MsgListener? = null

    @Synchronized
    fun add(key: String, item: Item) {
        if (seen.contains(key)) return
        seen.add(key)
        while (seen.size > 300) seen.remove(seen.first())
        unread.add(item)
        while (unread.size > 40) unread.removeAt(0)
    }

    @Synchronized
    fun count(kinds: Set<String>): Int {
        var n = 0
        for (x in unread) {
            if (kinds.contains(x.kind)) n++
        }
        return n
    }

    // takes up to max items (oldest first) of the given kinds
    @Synchronized
    fun take(kinds: Set<String>, max: Int): List<Item> {
        val out = ArrayList<Item>()
        val iter = unread.iterator()
        while (iter.hasNext() && out.size < max) {
            val x = iter.next()
            if (kinds.contains(x.kind)) {
                out.add(x)
                iter.remove()
            }
        }
        return out
    }
}

class MsgListener : NotificationListenerService() {

    // set to false if you want OTP / verification messages to be read aloud too
    private val hideCodes = true

    private val dialers = setOf(
        "com.google.android.dialer",
        "com.android.dialer",
        "com.android.server.telecom",
        "com.android.incallui",
        "com.samsung.android.dialer",
        "com.oplus.dialer",
        "com.coloros.phone"
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        MessageStore.listener = this
        scanActive()
    }

    override fun onListenerDisconnected() {
        MessageStore.listener = null
        super.onListenerDisconnected()
    }

    // also picks up notifications that are already showing in the notification bar
    fun scanActive() {
        try {
            val list = activeNotifications ?: return
            for (n in list) {
                handle(n)
            }
        } catch (e: Exception) {
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        try {
            handle(sbn)
        } catch (e: Exception) {
        }
    }

    private fun smsPackage(): String? {
        return try {
            android.provider.Telephony.Sms.getDefaultSmsPackage(this)
        } catch (e: Exception) {
            null
        }
    }

    private fun dialerPackage(): String? {
        return try {
            val tm = getSystemService(android.telecom.TelecomManager::class.java)
            tm?.defaultDialerPackage
        } catch (e: Exception) {
            null
        }
    }

    private fun handle(n: StatusBarNotification) {
        val pkg = n.packageName
        val note = n.notification
        if ((note.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((note.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val ex = note.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (title.isEmpty() && text.isEmpty()) return

        val isWa = pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b"
        val isMail = pkg == "com.google.android.gm"
        val isSms = pkg == smsPackage()
        val isDial = dialers.contains(pkg) || pkg == dialerPackage()
        if (!isWa && !isMail && !isSms && !isDial) return

        if (isDial) {
            val both = (title + " " + text).lowercase()
            if (!both.contains("missed")) return
            val who = listOf(title, text)
                .filter { it.isNotBlank() && !it.lowercase().contains("miss") }
                .joinToString(" ")
            MessageStore.add("missed|" + who + "|" + note.`when`, Item("missed", who, ""))
            return
        }

        if (isWa) {
            if (note.category == Notification.CATEGORY_CALL) return
            if (title == "WhatsApp" || title.isEmpty() || text.isEmpty()) return
        }
        if (isMail && title.isEmpty()) return
        if (Regex("^\\d+ (new )?(messages?|emails?)", RegexOption.IGNORE_CASE).containsMatchIn(text)) return

        val kind = if (isWa) "whatsapp" else if (isMail) "email" else "sms"
        var body = text
        if (hideCodes && Regex(
                "(?i)\\b(otp|verification code|one[- ]time|passcode|security code|cvv)\\b"
            ).containsMatchIn(title + " " + text)
        ) {
            body = "A message with a security code. Content hidden."
        }
        MessageStore.add(pkg + "|" + title + "|" + text + "|" + note.`when`, Item(kind, title, body))
    }
}

// END OF FILE
