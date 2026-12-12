package com.example.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import java.net.URLEncoder
import java.util.Locale

class VoiceService : Service(), TextToSpeech.OnInitListener {

    private val V = "(read|reading|check|any|new|unread|tell)"
    private val mailRe = Regex(
        "\\b" + V + "\\b.*\\b(e-?mails?|mails?|g ?mail|inbox)\\b" +
            "|\\b(e-?mails?|mails?|g ?mail|inbox)\\b.*\\b" + V + "\\b"
    )
    private val smsRe = Regex(
        "\\b" + V + "\\b.*\\b(sms|texts?|text messages?)\\b" +
            "|\\b(sms|texts?|text messages?)\\b.*\\b" + V + "\\b"
    )
    private val waRe = Regex(
        "\\b" + V + "\\b.*\\bwhatsapp\\b" +
            "|\\bwhatsapp\\b.*\\b(read|reading|check|messages?|unread)\\b"
    )
    private val allRe = Regex(
        "\\b" + V + "\\b.*\\b(messages?|notifications?)\\b" +
            "|\\b(messages?|notifications?)\\b.*\\b(read|reading|check)\\b"
    )

    // spoken name -> contact name in your phone. Add more as needed.
    private val aliases = mapOf(
        "boss" to "Boss",
        "ranjith" to "Ranjith"
    )

    // how people say it -> app name on the phone (order matters)
    private val sayings = listOf(
        "google maps" to "maps",
        "google pay" to "gpay",
        "g pay" to "gpay",
        "what's app" to "whatsapp",
        "whats app" to "whatsapp",
        "what app" to "whatsapp",
        "you tube" to "youtube",
        "g mail" to "gmail",
        "e-mail" to "gmail",
        "email" to "gmail",
        "chat gpt" to "chatgpt",
        "phone pe" to "phonepe",
        "twitter" to "x",
        "dialer" to "phone",
        "dial pad" to "phone"
    )

    private var sr: SpeechRecognizer? = null
    private val h = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var running = false
    private var speaking = false
    private var curId = ""
    private var lastSpoken = ""

    private val listenRun = Runnable { listen() }
    private val resumeRun = Runnable {
        speaking = false
        listen()
    }

    private val listener = object : RecognitionListener {
        override fun onResults(b: Bundle?) {
            val list = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            var spoke = false
            if (list != null && list.isNotEmpty()) {
                Toast.makeText(this@VoiceService, "Heard: " + list[0], Toast.LENGTH_SHORT).show()
                for (t in list) {
                    val done = try {
                        handle(t)
                    } catch (e: Exception) {
                        null
                    }
                    if (done != null) {
                        say(done)
                        spoke = true
                        break
                    }
                }
            }
            if (!spoke) again(250L)
        }

        override fun onError(e: Int) {
            if (speaking) return
            if (e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                again(200L)
            } else {
                resetRecognizer()
                again(1500L)
            }
        }

        override fun onReadyForSpeech(p: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(p: Bundle?) {}
        override fun onEvent(t: Int, p: Bundle?) {}
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    if (id == curId) finished()
                }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id == curId) finished()
                }
            })
        }
    }

    private fun finished() {
        h.post {
            h.removeCallbacks(resumeRun)
            h.postDelayed(resumeRun, 500L)
        }
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("v", "Voice", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "v")
            .setContentTitle("குரல் உதவியாளர் கேட்கிறது")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, n)
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition not available", Toast.LENGTH_LONG).show()
            return START_STICKY
        }
        running = true
        speaking = false
        h.removeCallbacksAndMessages(null)
        listen()
        return START_STICKY
    }

    private fun listen() {
        if (!running || speaking) return
        val r: SpeechRecognizer = sr ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(listener)
            sr = it
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-IN")
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        try {
            r.startListening(i)
        } catch (e: Exception) {
            resetRecognizer()
            again(1500L)
        }
    }

    private fun resetRecognizer() {
        try {
            sr?.destroy()
        } catch (e: Exception) {
        }
        sr = null
    }

    private fun again(delay: Long) {
        h.removeCallbacks(listenRun)
        h.postDelayed(listenRun, delay)
    }

    // speaks the text; the microphone is paused while speaking so it does not hear itself
    private fun say(text: String) {
        lastSpoken = text
        if (!ttsReady) {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            again(300L)
            return
        }
        speaking = true
        h.removeCallbacks(listenRun)
        h.removeCallbacks(resumeRun)
        try {
            sr?.cancel()
        } catch (e: Exception) {
        }
        val tamil = Regex("[\\u0B80-\\u0BFF]").containsMatchIn(text)
        var r = TextToSpeech.ERROR
        if (tamil) {
            r = tts?.setLanguage(Locale("ta", "IN")) ?: TextToSpeech.ERROR
        }
        if (!tamil || r < 0) {
            r = tts?.setLanguage(Locale("en", "IN")) ?: TextToSpeech.ERROR
            if (r < 0) tts?.setLanguage(Locale.US)
        }
        curId = "x" + System.nanoTime()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, curId)
        h.postDelayed(resumeRun, 10000L + text.length * 80L)
    }

    private fun norm(text: String): String {
        var s = text.lowercase(Locale.ROOT)
        for ((k, v) in sayings) {
            s = s.replace(k, v)
        }
        return s
    }

    // returns the sentence to speak when a command was done, or null
    private fun handle(raw: String): String? {
        val r = raw.lowercase(Locale.ROOT)
        val s = norm(raw)

        if (Regex("\\b(repeat|say again|read again|read it again)\\b").containsMatchIn(r)) {
            return if (lastSpoken.isNotEmpty()) lastSpoken else null
        }

        if (Regex("\\bmissed calls?\\b|\\bmiss calls?\\b").containsMatchIn(r)) {
            return readNow(setOf("missed"))
        }
        if (mailRe.containsMatchIn(r)) return readNow(setOf("email"))
        if (smsRe.containsMatchIn(r)) return readNow(setOf("sms"))
        if (waRe.containsMatchIn(s)) return readNow(setOf("whatsapp"))
        if (allRe.containsMatchIn(r)) {
            return readNow(setOf("whatsapp", "sms", "email", "missed"))
        }

        val isCall = Regex("\\b(call|dial)\\b").containsMatchIn(s)
        val isSearch = Regex("\\b(search|look up)\\b").containsMatchIn(s)
        val isPlay = Regex("\\bplay\\b").containsMatchIn(s)
        val isOpen = Regex("\\b(open|go to|launch|start)\\b").containsMatchIn(s)
        val isYt = s.contains("youtube")
        val isWa = s.contains("whatsapp")

        if (isCall && isWa) {
            return if (whatsappCall(s)) "Calling on WhatsApp" else null
        }
        if (isCall) {
            val num = findNumber(s) ?: return null
            startActivity(
                Intent(Intent.ACTION_CALL, Uri.parse("tel:" + num))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return "Calling"
        }
        if (isYt && (isSearch || isPlay)) {
            return youtubeSearch(s)
        }
        if (isSearch) {
            return if (webSearch(s)) "Searching" else null
        }
        if (isOpen) {
            val name = openApp(s) ?: return null
            return "Opening " + name
        }
        return null
    }

    private fun labelFor(k: String): String {
        return when (k) {
            "whatsapp" -> "WhatsApp messages"
            "sms" -> "text messages"
            "email" -> "emails"
            else -> "missed calls"
        }
    }

    private fun readNow(kinds: Set<String>): String {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        if (!flat.contains(packageName)) {
            return "Please turn on notification access for Voice Helper in settings"
        }
        MessageStore.listener?.scanActive()
        val total = MessageStore.count(kinds)
        if (total == 0) {
            return if (kinds.size == 1) "No new " + labelFor(kinds.first()) else "No new messages"
        }
        val items = MessageStore.take(kinds, 6)
        val left = total - items.size
        val sb = StringBuilder()
        if (total == 1) {
            sb.append("You have one new item. ")
        } else {
            sb.append("You have ").append(total).append(" new items. ")
        }
        for (m in items) {
            val t = if (m.text.length > 300) m.text.substring(0, 300) else m.text
            when (m.kind) {
                "whatsapp" -> sb.append("WhatsApp from ").append(m.from).append(". ").append(t).append(". ")
                "sms" -> sb.append("Text message from ").append(m.from).append(". ").append(t).append(". ")
                "email" -> sb.append("Email from ").append(m.from).append(". Subject: ").append(t).append(". ")
                else -> {
                    if (m.from.isBlank()) {
                        sb.append("Missed call. ")
                    } else {
                        sb.append("Missed call from ").append(m.from).append(". ")
                    }
                }
            }
        }
        if (left > 0) sb.append(left).append(" more. Ask again to hear the rest.")
        return sb.toString()
    }

    private fun youtubeSearch(s: String): String? {
        val q = s.replace("youtube", " ")
            .replace(Regex("\\b(search|look up|play|go to|open|for|the|in|on|please)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (q.isEmpty()) {
            val name = openApp(s) ?: return null
            return "Opening " + name
        }
        val u = Uri.parse("https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8"))
        val yt = Intent(Intent.ACTION_VIEW, u)
            .setPackage("com.google.android.youtube")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(yt)
        } catch (e: Exception) {
            startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return "Searching YouTube"
    }

    private fun webSearch(s: String): Boolean {
        val q = s
            .replace(Regex("\\b(search|look up|google|go to|open|for|the|in|on|please)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (q.isEmpty()) return false
        val u = Uri.parse("https://www.google.com/search?q=" + URLEncoder.encode(q, "UTF-8"))
        startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    // opens the installed app whose name appears in what was said; returns its name
    private fun openApp(s: String): String? {
        val pm = packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val words = s.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        val compact = words.joinToString("")
        var bestPkg: String? = null
        var bestLabel: String? = null
        var bestLen = 0
        for (ri in pm.queryIntentActivities(main, 0)) {
            val label = ri.loadLabel(pm).toString()
            val lc = label.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
            if (lc.isEmpty()) continue
            val hit = if (lc.length >= 3) compact.contains(lc) else words.contains(lc)
            if (hit && lc.length > bestLen) {
                bestPkg = ri.activityInfo.packageName
                bestLabel = label
                bestLen = lc.length
            }
        }
        val pkg = bestPkg ?: return null
        val li = pm.getLaunchIntentForPackage(pkg) ?: return null
        startActivity(li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return bestLabel
    }

    private fun nameCandidates(s: String): List<String> {
        val names = LinkedHashSet<String>()
        for ((k, v) in aliases) {
            if (s.contains(k)) names.add(v)
        }
        val cleaned = s
            .replace(Regex("\\b(call|dial|whatsapp|video|on|to|please|open|voice)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        for (w in cleaned.split(" ")) {
            if (w.length > 2) names.add(w)
        }
        return names.toList()
    }

    private fun whatsappCall(s: String): Boolean {
        val mime = "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"
        for (n in nameCandidates(s)) {
            val c = contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data._ID),
                ContactsContract.Data.MIMETYPE + "=? AND " + ContactsContract.Data.DISPLAY_NAME + " LIKE ?",
                arrayOf(mime, "%" + n + "%"),
                null
            )
            c?.use {
                if (it.moveToFirst()) {
                    val id = it.getLong(0)
                    val i = Intent(Intent.ACTION_VIEW)
                        .setDataAndType(Uri.parse("content://com.android.contacts/data/" + id), mime)
                        .setPackage("com.whatsapp")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(i)
                    return true
                }
            }
        }
        return false
    }

    private fun findNumber(s: String): String? {
        val col = ContactsContract.CommonDataKinds.Phone.NUMBER
        for (n in nameCandidates(s)) {
            val c = contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(col),
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                arrayOf("%" + n + "%"),
                null
            )
            c?.use {
                if (it.moveToFirst()) return it.getString(0)
            }
        }
        return null
    }

    override fun onDestroy() {
        running = false
        h.removeCallbacksAndMessages(null)
        resetRecognizer()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}

// END OF FILE
