package uz.oilanazorati.parentcontrol.ui

import android.content.ContentValues
import android.graphics.Typeface
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.provider.MediaStore
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.firebase.crashlytics.FirebaseCrashlytics
import io.agora.rtc2.Constants
import uz.oilanazorati.parentcontrol.R
import uz.oilanazorati.parentcontrol.repo.FirebaseRepo
import uz.oilanazorati.parentcontrol.service.LiveListenService
import uz.oilanazorati.parentcontrol.service.LiveListenState
import uz.oilanazorati.parentcontrol.util.VoiceLimit
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ota-ona tomonidagi jonli ovoz ekrani — Agora orqali (3-oktabr, WebRTC
 * O'RNIGA). Haqiqiy sessiya endi [LiveListenService]da yashaydi (shu sabab
 * bu ekrandan chiqib boshqa bo'limga o'tilsa ham, hatto ilovadan butunlay
 * chiqib ketilsa ham ovoz eshitilaverdi) — bu Activity faqat boshqarish
 * tugmalarini ko'rsatadi va [LiveListenState]ni kuzatib UI'ni yangilaydi.
 *
 * MUHIM TARIXIY ESLATMA: bu funksiya avval (8-sentabrdan buyon) WebRTC
 * (io.github.webrtc-sdk) orqali ishlagan, lekin native ishga tushirish
 * bosqichida BARCHA sinalgan qurilmalarda, kutubxona versiyasidan qat'i
 * nazar, SIGTRAP bilan qulab tushardi — sabab aniqlanmadi (ruxsat, R8,
 * crashlytics-ndk, TensorFlow Lite — hech biri yordam bermadi). Keyin
 * oddiy Firestore+AudioTrack usuliga qaytarildi (ishladi, lekin Firebase
 * kvotasini ko'p sarflardi). Endi Agora — millionlab qurilmada sinalgan,
 * professional xizmat — ishlatilmoqda: past kechikish (WebRTC darajasida),
 * lekin signalizatsiya (SDP/ICE) butunlay Agora serverlarida, bizning
 * kodimizda emas — shu sabab avvalgi crash turi bu yerda takrorlanishi
 * deyarli mumkin emas.
 */
class AmbientListenActivity : AppCompatActivity() {
    private val crashlytics = FirebaseCrashlytics.getInstance()

    private lateinit var status: TextView
    private lateinit var limitInfo: TextView
    private lateinit var waveform: AudioWaveformView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var recordButton: Button

    // Tezroq boshlash uchun: ekran ochilganda premium va limit oldindan tekshiriladi
    private var cachedPremium: Boolean? = null
    private var cachedAdmin = false
    private var cachedRemaining: Int? = null
    private var cacheAtMs = 0L

    private var isRecordingAudio = false
    private var recordingTempFile: File? = null

    private val poller = Handler(Looper.getMainLooper())
    private val pollTick = object : Runnable {
        override fun run() {
            renderState()
            poller.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        crashlytics.setCustomKey("ovoz_activity", "AmbientListenActivity")
        crashlytics.setCustomKey("ovoz_transport", "agora")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 28)
            setBackgroundColor(getColor(R.color.color_bg))
        }
        val title = TextView(this).apply {
            text = "Ovoz"
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                ContextCompat.getDrawable(this@AmbientListenActivity, R.drawable.ic_mic_wave)?.mutate()?.also { it.setTint(getColor(R.color.color_primary)) },
                null, null, null
            )
            compoundDrawablePadding = (12 * resources.displayMetrics.density).toInt()
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.color_text_primary))
        }
        status = StatusTextView(this).apply {
            text = "Tayyor"
            textSize = 14f
            setPadding(0, 18, 0, 18)
            setTextColor(getColor(R.color.color_text_secondary))
        }
        val buildTag = TextView(this).apply {
            text = "build ${uz.oilanazorati.parentcontrol.BuildConfig.BUILD_TAG}"
            textSize = 11f
            setTextColor(getColor(R.color.color_text_secondary))
        }
        startButton = Button(this).apply {
            text = "Eshitishni boshlash"
            setTextColor(getColor(R.color.color_text_primary))
            setBackgroundResource(R.drawable.bg_card_theme)
            val icon = ContextCompat.getDrawable(this@AmbientListenActivity, R.drawable.ic_play)?.mutate()
            icon?.setColorFilter(currentTextColor, android.graphics.PorterDuff.Mode.SRC_IN)
            setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = 16
        }
        stopButton = Button(this).apply {
            text = "To'xtatish"
            isEnabled = false
            setTextColor(getColor(R.color.color_text_primary))
            setBackgroundResource(R.drawable.bg_card_theme)
            val icon = ContextCompat.getDrawable(this@AmbientListenActivity, R.drawable.ic_stop)?.mutate()
            icon?.setColorFilter(currentTextColor, android.graphics.PorterDuff.Mode.SRC_IN)
            setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = 16
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = (16 * resources.displayMetrics.density).toInt()
            }
        }
        recordButton = Button(this).apply {
            text = "Ovoz yozishni boshlash"
            isEnabled = false
            setTextColor(getColor(R.color.color_text_primary))
            setBackgroundResource(R.drawable.bg_card_theme)
            val icon = ContextCompat.getDrawable(this@AmbientListenActivity, R.drawable.ic_record_dot)?.mutate()
            icon?.setTint(android.graphics.Color.RED)
            setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = 12
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = (10 * resources.displayMetrics.density).toInt() }
        }
        limitInfo = StatusTextView(this).apply {
            textSize = 13f
            setPadding(0, 0, 0, 12)
            setTextColor(getColor(R.color.color_text_secondary))
        }
        waveform = AudioWaveformView(this).apply {
            val d = resources.displayMetrics.density
            layoutParams = LinearLayout.LayoutParams(-1, (150 * d).toInt()).apply {
                topMargin = (20 * d).toInt()
                bottomMargin = (20 * d).toInt()
            }
        }
        root.addView(title)
        root.addView(buildTag)
        root.addView(status)
        root.addView(limitInfo)
        // To'lqin animatsiyasi endi tugmalarga yopishib turmaydi: ustida
        // kattaroq, ostida kichikroq bo'sh joy — shu sabab u pastdan ko'tarilib,
        // ekranning o'rtaroq qismida turadi.
        root.addView(android.widget.Space(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1.4f) })
        root.addView(waveform)
        root.addView(android.widget.Space(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 0.6f) })
        root.addView(startButton)
        root.addView(stopButton)
        root.addView(recordButton)
        setContentView(root)

        startButton.setOnClickListener {
            val fresh = System.currentTimeMillis() - cacheAtMs < 120_000
            val rem = cachedRemaining
            if (cachedPremium == true && rem != null && fresh) {
                beginWithLimit(cachedAdmin, rem)
                return@setOnClickListener
            }
            FirebaseRepo.checkIsPremium { isPremium ->
                if (!isPremium) {
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("⭐ Premium kerak")
                        .setMessage("Jonli ovoz eshitish faqat premium foydalanuvchilar uchun mavjud.")
                        .setPositiveButton("Premiumni ochish") { _, _ -> startActivity(android.content.Intent(this, PremiumActivity::class.java)) }
                        .setNegativeButton("Bekor qilish", null)
                        .show()
                    return@checkIsPremium
                }
                VoiceLimit.load { admin, remaining ->
                    if (remaining == null) {
                        status.text = "⚠️ Limitni tekshirib bo'lmadi. Internetni tekshirib, qayta urinib ko'ring"
                        return@load
                    }
                    beginWithLimit(admin, remaining)
                }
            }
        }
        stopButton.setOnClickListener { cacheAtMs = 0L; LiveListenService.stop(this) }
        recordButton.setOnClickListener { if (isRecordingAudio) stopAudioRecordingAndSave() else startAudioRecording() }
        refreshLimitInfo()
        FirebaseRepo.checkIsPremium { p -> cachedPremium = p }
    }

    override fun onResume() {
        super.onResume()
        poller.post(pollTick)
    }

    override fun onPause() {
        poller.removeCallbacks(pollTick)
        super.onPause()
    }

    private fun beginWithLimit(admin: Boolean, remaining: Int) {
        cachedAdmin = admin
        cachedRemaining = remaining
        cacheAtMs = System.currentTimeMillis()
        if (!admin && remaining <= 0) {
            status.text = "⏳ Bugungi 30 daqiqalik limit tugadi. Ertaga qayta tiklanadi"
            limitInfo.text = "⏱ Bugun qoldi: 00:00 / ${VoiceLimit.format(VoiceLimit.DAILY_SECONDS)}"
            return
        }
        startButton.isEnabled = false
        stopButton.isEnabled = true
        status.text = "⏳ Bola qurilmasidan kutilmoqda..."
        LiveListenService.start(this, admin, remaining)
    }

    private fun refreshLimitInfo() {
        VoiceLimit.load { admin, remaining ->
            if (remaining != null) { cachedAdmin = admin; cachedRemaining = remaining; cacheAtMs = System.currentTimeMillis() }
            limitInfo.text = when {
                admin -> "♾️ Cheksiz (admin)"
                remaining == null -> ""
                else -> "⏱ Bugun qoldi: ${VoiceLimit.format(remaining)} / ${VoiceLimit.format(VoiceLimit.DAILY_SECONDS)}"
            }
        }
    }

    /** [LiveListenState]dan ekranga joriy holatni chizadi — xizmat qaysi bo'limda bo'lsa ham shu yerga yetib keladi. */
    private fun renderState() {
        val phase = LiveListenState.phase
        status.text = LiveListenState.statusText
        waveform.setActive(phase == LiveListenState.Phase.CONNECTED)
        startButton.isEnabled = phase == LiveListenState.Phase.IDLE
        stopButton.isEnabled = phase != LiveListenState.Phase.IDLE
        recordButton.isEnabled = phase == LiveListenState.Phase.CONNECTED
        if (phase == LiveListenState.Phase.IDLE) {
            if (isRecordingAudio) stopAudioRecordingAndSave()
            if (!recordButton.isEnabled) recordButton.text = "Ovoz yozishni boshlash"
        }
    }

    private fun startAudioRecording() {
        val rtc = LiveListenState.engineRef
        if (rtc == null || LiveListenState.phase != LiveListenState.Phase.CONNECTED) {
            status.text = "Avval bola ovozi ulanishini kuting"
            return
        }
        try {
            val dir = File(cacheDir, "voice-recordings")
            if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("Yozuv papkasi yaratilmadi")
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "OilaNazorati_$stamp.aac")
            // Agora Voice SDK 4.7.0 supports this recording overload.
            // Local microphone capture is disabled for this listener, so the
            // channel recording contains the subscribed remote voice only.
            val result = rtc.startAudioRecording(file.absolutePath, Constants.AUDIO_RECORDING_QUALITY_MEDIUM)
            if (result != Constants.ERR_OK) throw IllegalStateException("Agora recording: $result")
            recordingTempFile = file; isRecordingAudio = true
            LiveListenState.isRecording = true
            recordButton.text = "⏹ Yozishni to'xtatish"; status.text = "🔴 Jonli ovoz · 🎙 Yozilmoqda"
        } catch (t: Throwable) {
            crashlytics.recordException(t); isRecordingAudio = false; recordingTempFile = null
            recordButton.text = "Ovoz yozishni boshlash"; status.text = "❌ Ovoz yozilmadi: ${t.message ?: "xato"}"
        }
    }

    private fun stopAudioRecordingAndSave() {
        if (!isRecordingAudio) return
        isRecordingAudio = false; LiveListenState.isRecording = false
        recordButton.text = "Ovoz yozishni boshlash"
        try {
            val result = LiveListenState.engineRef?.stopAudioRecording() ?: Constants.ERR_FAILED
            val file = recordingTempFile; recordingTempFile = null
            if (result != Constants.ERR_OK || file == null || !file.exists() || file.length() <= 0L) { status.text = "⚠️ Yozuv saqlanmadi"; return }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name); put(MediaStore.MediaColumns.MIME_TYPE, "audio/aac")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OilaNazorati")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("Downloads papkasi ochilmadi")
                try {
                    contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: throw IllegalStateException("Faylga yozib bo'lmadi")
                    contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                } catch (t: Throwable) { contentResolver.delete(uri, null, null); throw t }
            } else {
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_MUSIC), "OilaNazorati"); if (!dir.exists()) dir.mkdirs()
                file.copyTo(File(dir, file.name), overwrite = true)
            }
            file.delete()
            android.widget.Toast.makeText(this, "🎧 Yozuv Downloads/OilaNazorati papkasiga saqlandi", android.widget.Toast.LENGTH_LONG).show()
            status.text = if (LiveListenState.phase == LiveListenState.Phase.CONNECTED) "🔴 Jonli ovoz" else "Yozuv saqlandi"
        } catch (t: Throwable) { crashlytics.recordException(t); status.text = "⚠️ Yozuvni saqlashda xato: ${t.message ?: "xato"}" }
    }
}
