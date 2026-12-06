package uz.oilanazorati.parentcontrol.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import io.agora.rtc2.ChannelMediaOptions
import io.agora.rtc2.Constants
import io.agora.rtc2.IRtcEngineEventHandler
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.RtcEngineConfig
import uz.oilanazorati.parentcontrol.R
import uz.oilanazorati.parentcontrol.repo.FirebaseRepo
import uz.oilanazorati.parentcontrol.ui.AmbientListenActivity
import uz.oilanazorati.parentcontrol.util.VoiceLimit
import java.util.UUID

/**
 * Ota-ona "Ovoz" (jonli eshitish) sessiyasini AmbientListenActivity'dan
 * MUSTAQIL ravishda tirik ushlab turadigan foreground xizmat.
 *
 * Nega kerak: avval Agora RtcEngine to'g'ridan-to'g'ri AmbientListenActivity
 * ichida yashardi — Activity yopilishi bilan (ekrandan chiqilsa, masalan
 * Screenshot bo'limiga o'tilsa) ovoz ham uzilib qolardi. Endi sessiya shu
 * xizmatda yashaydi: ota-ona ILOVA ICHIDA boshqa bo'limlarga o'tsa ham
 * (Telegram'da musiqa bo'limidan chiqib boshqa ekranga o'tgandagi kabi)
 * ovoz eshitilaverdi. Ammo ota-ona ILOVADAN BUTUNLAY chiqsa (Uy tugmasi,
 * boshqa ilovaga o'tish, so'nggi ilovalardan olib tashlash) — ovoz ham
 * avtomatik to'xtaydi; buni [LiveListenBar] kuzatib turadi.
 *
 * Holat [LiveListenState] orqali e'lon qilinadi — AmbientListenActivity va
 * [LiveListenBar] (barcha ekranlar tepasidagi mini-panel) shu holatni
 * kuzatib, UI'ni yangilaydi.
 */
class LiveListenService : Service() {
    private val db = FirebaseFirestore.getInstance()
    private val crashlytics = FirebaseCrashlytics.getInstance()
    private var requestListener: ListenerRegistration? = null
    private var currentRequestId: String? = null
    private var stopping = false

    private var connectedAtMs = 0L
    private var flushedSeconds = 0
    private var usageDay = ""
    private var usedBase = 0
    private var segmentStartElapsed = 0
    private var remainingAtStart = 0
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            onTick()
            if (connectedAtMs != 0L) ticker.postDelayed(this, 1000)
        }
    }

    companion object {
        const val CHANNEL_ID = "oila_nazorati_listen"
        const val NOTIFICATION_ID = 513
        const val ACTION_START = "uz.oilanazorati.parentcontrol.action.START_LISTEN"
        const val ACTION_STOP = "uz.oilanazorati.parentcontrol.action.STOP_LISTEN"
        const val EXTRA_ADMIN = "admin"
        const val EXTRA_REMAINING = "remaining"
        private const val USAGE_FLUSH_SECONDS = 60

        /** Premium/limit tekshiruvi UI qatlamida (Activity) bajariladi, so'ng shu chaqiriladi. */
        fun start(context: Context, admin: Boolean, remaining: Int) {
            val i = Intent(context, LiveListenService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_ADMIN, admin)
                .putExtra(EXTRA_REMAINING, remaining)
            androidx.core.content.ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, LiveListenService::class.java).setAction(ACTION_STOP))
        }
    }

    private val rtcHandler = object : IRtcEngineEventHandler() {
        override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) {
            crashlytics.log("Agora parent (service): joined channel=$channel uid=$uid")
            if (currentRequestId != null) {
                LiveListenState.statusText = "⏳ Ovoz kanali ulandi, bola kutilmoqda..."
            }
        }

        override fun onUserJoined(uid: Int, elapsed: Int) {
            try {
                val rtc = LiveListenState.engineRef
                rtc?.muteRemoteAudioStream(uid, false)
                rtc?.adjustUserPlaybackSignalVolume(uid, 100)
                rtc?.adjustPlaybackSignalVolume(100)
                rtc?.setDefaultAudioRoutetoSpeakerphone(true)
                rtc?.setEnableSpeakerphone(true)
            } catch (t: Throwable) {
                crashlytics.recordException(t)
            }
            LiveListenState.phase = LiveListenState.Phase.CONNECTED
            LiveListenState.statusText = "🔴 Jonli ovoz"
            updateNotification()
            startCounting()
        }

        override fun onUserOffline(uid: Int, reason: Int) {
            if (currentRequestId != null) resetState("To'xtatildi")
        }

        override fun onError(err: Int) {
            crashlytics.setCustomKey("agora_parent_error_code", err)
            crashlytics.log("Agora parent (service): onError=$err")
            if (currentRequestId != null) resetState("❌ Agora xatosi: $err")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, readyNotification(), foregroundTypes())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopListening("To'xtatildi"); stopSelf() }
            else -> {
                if (currentRequestId == null) {
                    val admin = intent?.getBooleanExtra(EXTRA_ADMIN, false) ?: false
                    val remaining = intent?.getIntExtra(EXTRA_REMAINING, 0) ?: 0
                    beginWithLimit(admin, remaining)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun beginWithLimit(admin: Boolean, remaining: Int) {
        LiveListenState.isAdminUser = admin
        remainingAtStart = remaining
        usageDay = VoiceLimit.dayKey()
        usedBase = if (admin) 0 else VoiceLimit.DAILY_SECONDS - remaining
        segmentStartElapsed = 0
        if (!admin && remaining <= 0) {
            LiveListenState.statusText = "⏳ Bugungi 30 daqiqalik limit tugadi. Ertaga qayta tiklanadi"
            stopSelf()
            return
        }
        startListening()
    }

    private fun familyAndChild(): Pair<String, String>? {
        val family = FirebaseRepo.familyCode ?: return null
        val child = FirebaseRepo.childId ?: return null
        return family to child
    }

    private fun requestDoc() = familyAndChild()?.let { (family, child) ->
        db.collection("families").document(family).collection("children").document(child)
            .collection("mic_requests").document("current")
    }

    private fun startListening() {
        if (currentRequestId != null) return
        val doc = requestDoc() ?: run {
            LiveListenState.statusText = "❌ Oila/bola aniqlanmadi"
            stopSelf()
            return
        }
        stopping = false
        val requestId = "req_${System.currentTimeMillis()}"
        val channelName = "oz_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        currentRequestId = requestId
        LiveListenState.phase = LiveListenState.Phase.CONNECTING
        LiveListenState.statusText = "⏳ Bola qurilmasidan kutilmoqda..."
        crashlytics.log("Ovoz (Agora, service): so'rov yuborilmoqda")

        requestListener?.remove()
        requestListener = doc.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists() || currentRequestId != requestId) return@addSnapshotListener
            val data = snap.data.orEmpty()
            if (data["requestId"] != requestId) return@addSnapshotListener
            when (data["status"] as? String) {
                "failed" -> resetState("❌ ${data["error"] as? String ?: "Mikrofonni ulab bo'lmadi"}")
            }
        }

        doc.set(mapOf(
            "requestId" to requestId,
            "status" to "requested",
            "transport" to "agora",
            "channelName" to channelName,
            "requestedByUid" to (FirebaseAuth.getInstance().currentUser?.uid ?: ""),
            "updatedAt" to System.currentTimeMillis()
        )).addOnFailureListener { e ->
            crashlytics.recordException(e)
            resetState("❌ So'rov yuborilmadi")
        }

        try {
            val config = RtcEngineConfig()
            config.mContext = applicationContext
            config.mAppId = AgoraConfig.APP_ID
            config.mEventHandler = rtcHandler
            config.mChannelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING
            val rtc = RtcEngine.create(config)
            LiveListenState.engineRef = rtc
            rtc.enableAudio()
            rtc.disableVideo()
            rtc.enableLocalAudio(false)
            rtc.setDefaultAudioRoutetoSpeakerphone(true)
            rtc.setEnableSpeakerphone(true)
            rtc.setAudioProfile(
                Constants.AUDIO_PROFILE_SPEECH_STANDARD,
                Constants.AUDIO_SCENARIO_GAME_STREAMING
            )
            rtc.adjustPlaybackSignalVolume(100)
            val options = ChannelMediaOptions()
            options.channelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING
            options.clientRoleType = Constants.CLIENT_ROLE_AUDIENCE
            options.publishMicrophoneTrack = false
            options.autoSubscribeAudio = true
            options.autoSubscribeVideo = false

            val joinResult = rtc.joinChannel(AgoraConfig.token(channelName), channelName, 0, options)
            if (joinResult != Constants.ERR_OK) {
                throw IllegalStateException("Agora joinChannel failed: $joinResult")
            }
        } catch (t: Throwable) {
            crashlytics.recordException(t)
            requestDoc()?.update(mapOf("status" to "stop_requested", "requestId" to requestId, "updatedAt" to System.currentTimeMillis()))
            resetState("❌ Ulanishda xato")
        }
    }

    private fun stopListening(message: String = "To'xtatildi") {
        stopping = true
        val requestId = currentRequestId
        if (requestId != null) {
            requestDoc()?.update(mapOf("status" to "stop_requested", "requestId" to requestId, "updatedAt" to System.currentTimeMillis()))
        }
        resetState(message)
        stopping = false
    }

    /** Bola ovozi kelgan paytdan boshlab vaqt hisoblanadi. */
    private fun startCounting() {
        if (connectedAtMs != 0L) return
        connectedAtMs = SystemClock.elapsedRealtime()
        flushedSeconds = 0
        ticker.removeCallbacks(tick)
        ticker.post(tick)
    }

    private fun elapsedSeconds(): Int =
        if (connectedAtMs == 0L) 0 else ((SystemClock.elapsedRealtime() - connectedAtMs) / 1000).toInt()

    private fun onTick() {
        if (currentRequestId == null || connectedAtMs == 0L) return
        if (LiveListenState.isAdminUser) {
            LiveListenState.statusText = "🔴 Jonli ovoz · ♾️ Cheksiz (admin)"
            return
        }
        val elapsed = elapsedSeconds()
        val left = remainingAtStart - elapsed
        LiveListenState.statusText = "🔴 Jonli ovoz · ⏱ ${VoiceLimit.format(left)}"
        LiveListenState.remainingSeconds = left
        if (elapsed - flushedSeconds >= USAGE_FLUSH_SECONDS) {
            flushUsage(elapsed)
            flushedSeconds = elapsed
        }
        if (left <= 0) stopListening("⏳ Kunlik 30 daqiqalik limit tugadi. Ertaga qayta tiklanadi")
    }

    private fun flushUsage(elapsed: Int) {
        val today = VoiceLimit.dayKey()
        if (today != usageDay) {
            usageDay = today
            usedBase = 0
            segmentStartElapsed = flushedSeconds
        }
        VoiceLimit.setUsage(usedBase + (elapsed - segmentStartElapsed).coerceAtLeast(0))
    }

    private fun stopCounting() {
        ticker.removeCallbacks(tick)
        if (!LiveListenState.isAdminUser && connectedAtMs != 0L) {
            val rest = elapsedSeconds() - flushedSeconds
            if (rest > 0) flushUsage(elapsedSeconds())
        }
        connectedAtMs = 0L
        flushedSeconds = 0
    }

    private fun resetState(message: String) {
        stopCounting()
        requestListener?.remove()
        requestListener = null
        try { LiveListenState.engineRef?.leaveChannel() } catch (_: Throwable) {}
        if (LiveListenState.engineRef != null) { try { RtcEngine.destroy() } catch (_: Throwable) {} }
        LiveListenState.reset()
        LiveListenState.statusText = message
        currentRequestId = null
        stopSelf()
    }

    private fun foregroundTypes(): Int =
        if (Build.VERSION.SDK_INT >= 29) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL_ID, "Jonli ovoz", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, AmbientListenActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val flags = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getActivity(this, 0, i, flags)
    }

    private fun stopIntent(): PendingIntent {
        val i = Intent(this, LiveListenService::class.java).setAction(ACTION_STOP)
        val flags = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getService(this, 0, i, flags)
    }

    private fun readyNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_oila)
        .setContentTitle("🔴 Jonli ovoz ulanmoqda...")
        .setContentText("Bola qurilmasidan kutilmoqda")
        .setContentIntent(openAppIntent())
        .addAction(0, "To'xtatish", stopIntent())
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setOngoing(true).setShowWhen(false).build()

    private fun activeNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_oila)
        .setContentTitle("🔴 Jonli ovoz eshitilmoqda")
        .setContentText("Panelga qaytish uchun bosing")
        .setContentIntent(openAppIntent())
        .addAction(0, "To'xtatish", stopIntent())
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setOngoing(true).setShowWhen(false).build()

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, activeNotification())
    }

    override fun onDestroy() {
        if (currentRequestId != null && !stopping) {
            requestDoc()?.update(mapOf("status" to "stop_requested", "updatedAt" to System.currentTimeMillis()))
        }
        stopCounting()
        requestListener?.remove()
        try { LiveListenState.engineRef?.leaveChannel() } catch (_: Throwable) {}
        if (LiveListenState.engineRef != null) { try { RtcEngine.destroy() } catch (_: Throwable) {} }
        LiveListenState.reset()
        super.onDestroy()
    }
}

/**
 * [LiveListenService] e'lon qiladigan jonli holat — AmbientListenActivity va
 * [LiveListenBar] shu yerdan o'qiydi. Yozuvchi faqat xizmatning o'zi.
 */
object LiveListenState {
    enum class Phase { IDLE, CONNECTING, CONNECTED }

    @Volatile var phase: Phase = Phase.IDLE
    @Volatile var statusText: String = "Tayyor"
    @Volatile var remainingSeconds: Int? = null
    @Volatile var isAdminUser: Boolean = false
    @Volatile var isRecording: Boolean = false
    @Volatile var engineRef: RtcEngine? = null

    fun reset() {
        phase = Phase.IDLE
        remainingSeconds = null
        isRecording = false
        engineRef = null
    }
}
