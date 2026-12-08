package uz.oilanazorati.parentcontrol.service

import android.app.*
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.provider.ContactsContract
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import uz.oilanazorati.parentcontrol.R
import uz.oilanazorati.parentcontrol.model.AppUsageEvent
import uz.oilanazorati.parentcontrol.model.LocationEvent
import uz.oilanazorati.parentcontrol.repo.FirebaseRepo
import uz.oilanazorati.parentcontrol.util.ContactSyncHelper
import uz.oilanazorati.parentcontrol.util.SimInfoSync
import uz.oilanazorati.parentcontrol.util.ChildAppAppearanceManager

/**
 * Doimiy fon xizmati. Asosiy vazifalari:
 *  1) Har LOCATION_INTERVAL_MS'da bir marta joylashuvni Firestore'ga yozadi
 *  2) Har USAGE_POLL_INTERVAL_MS'da UsageStatsManager orqali qaysi ilova
 *     qachon old planga chiqib/tushganini o'qib, sessiya sifatida yozadi
 *  3) CallLogObserver orqali tizimning o'z "Qo'ng'iroqlar tarixi"
 *     jadvalidagi o'zgarishlarni kuzatib, yangi qo'ng'iroqlarni
 *     (turi, davomiyligi bilan birga) Firestore'ga yozadi
 *  4) SmsSentObserver orqali `content://sms` jadvalidagi yuborilgan
 *     xabarlarni kuzatadi (kiruvchi SMS esa SmsReceiver orqali darhol
 *     ushlanadi)
 *  5) Saqlangan kontaktlarni (faqat ism + anonim rang-hash, RAQAMSIZ)
 *     AVTOMATIK sinxronlaydi.
 *  6) Faol SIM kartalar soni, operatori va Android taqdim qilgan telefon
 *     raqamlarini ota-ona paneli uchun sinxronlaydi.
 */
class MonitorForegroundService : Service() {

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var lastUsageQueryMs = System.currentTimeMillis() - 60_000
    // MUHIM: bu MUSTAHKAM (sinf darajasidagi) xarita bo'lishi SHART, pollAppUsage()
    // ichidagi mahalliy o'zgaruvchi EMAS. Ilova ochilgani (MOVE_TO_FOREGROUND) va
    // yopilgani (MOVE_TO_BACKGROUND) ko'pincha ikki xil so'rov (poll) oralig'ida
    // sodir bo'ladi — masalan, bola 20 daqiqa YouTube ko'rsa-yu, so'rov har 5
    // daqiqada bir marta ishga tushsa, "ochilgan" vaqt bitta chaqiriqda, "yopilgan"
    // vaqt esa 3-4 chaqiriqdan keyin keladi. Xarita mahalliy bo'lsa, har safar
    // bo'shatilib, mos kelmay qoladi va BUTUN sessiya hisobga olinmay qoladi (0
    // daqiqa deb yoziladi) — aynan shu sabab uzoq foydalanishlar vaqti noto'g'ri
    // (kam yoki yo'q) ko'rsatib kelgan.
    private val openAppTimestamps = HashMap<String, Long>()
    private var contactsObserver: ContentObserver? = null
    private var smsSentObserver: ContentObserver? = null
    private var callLogObserver: ContentObserver? = null
    private var liveTrackingListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var liveTrackingUntilMs = 0L
    private var liveTrackingLoopRunning = false

    private val locationPrefs by lazy { getSharedPreferences("location_filter", Context.MODE_PRIVATE) }

    companion object {
        const val CHANNEL_ID = "oila_nazorati_monitor_v2"
        const val NOTIF_ID = 1
        const val LOCATION_PROMPT_CHANNEL_ID = "oila_nazorati_location_prompt_v2"
        const val LOCATION_PROMPT_NOTIF_ID = 2
        private const val MIN_SUSPICIOUS_JUMP_METERS = 500f
        private const val MAX_PLAUSIBLE_SPEED_KMH = 200.0
        private const val KEY_LAST_LAT = "last_lat"
        private const val KEY_LAST_LNG = "last_lng"
        private const val KEY_LAST_TIME_MS = "last_time_ms"
        const val LOCATION_INTERVAL_MS = 30 * 60 * 1000L
        const val LIVE_LOCATION_INTERVAL_MS = 8 * 1000L
        // Ilova ishlatilishini kuzatish tarixi to'liq saqlanadi — faqat
        // qanchalik tez-tez tekshirilishi kamaytirilgan (batareya tejash).
        const val USAGE_POLL_INTERVAL_MS = 5 * 60 * 1000L
        const val CONTACTS_RESYNC_INTERVAL_MS = 12 * 60 * 60 * 1000L
        // Oddiy (jonli kuzatish bo'lmagan) joylashuv so'rovlari uchun: yaqinda
        // olingan joylashuv keshi bo'lsa, GPS'ni qayta ishga tushirmay o'shani
        // ishlatadi — quvvat ko'p sarflaydigan GPS so'rovlarini kamaytiradi.
        private const val NORMAL_LOCATION_MAX_AGE_MS = 5 * 60 * 1000L
    }

    private var agoraMicRequestListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var childAppearanceListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var childShortcutListener: com.google.firebase.firestore.ListenerRegistration? = null

    override fun onCreate() {
        super.onCreate()
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        // Android talabiga ko'ra startForeground() darhol chaqirilishi kerak
        // (aks holda tizim xizmatni ANR sifatida o'ldirishi mumkin) — shuning
        // uchun versiya tekshiruvini undan KEYIN, asinxron qilib bajaramiz.
        startForeground(NOTIF_ID, buildNotification())

        // MUHIM: eskirgan (Firestore'dagi minSupportedVersionCode'dan past)
        // ilova nusxalari kuzatuvni UMUMAN BOSHLAMAYDI — xizmat darhol
        // to'xtaydi. Shu bilan eski, xato tuzatilmagan kod Firestore
        // yozuv kvotasini sarflashda davom eta olmaydi, hattoki foydalanuvchi
        // ilovani hech qachon ochmasa ham (MainActivity'dagi tekshiruv
        // faqat ilova OCHILGANDA ishlaydi, bu esa fon xizmatining o'zini
        // himoya qiladi). Tarmoq xatosi bo'lsa — xizmat oddiy davom etadi
        // (fail-open), internet yo'qligida kuzatuv butunlay o'chib
        // qolmasligi uchun.
        FirebaseRepo.checkMinRequiredVersion(uz.oilanazorati.parentcontrol.BuildConfig.VERSION_CODE) { mustUpdate, _ ->
            if (mustUpdate) {
                stopSelf()
                return@checkMinRequiredVersion
            }
            registerChildAppearanceListener()
            registerChildShortcutListener()
            registerAgoraMicRequestListener()
            registerCallLogObserver()
            registerContactsObserver()
            registerSmsSentObserver()
            registerLiveTrackingListener()
            SimInfoSync.start(applicationContext)
            schedulePeriodicWork()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Har servis qayta ishga tushganda SIM/joylashuv/foydalanish ishini
        // TAKRORLAMAYMIZ — SimInfoSync.start() (onCreate) allaqachon
        // dastlabki sinxronlashni bajaradi va SIM o'zgarishini kuzatib
        // turadi. Bu keraksiz Firestore yozuvlari va batareya sarfini
        // oldini oladi (funksional o'zgarish yo'q — faqat takroriy chaqiruv
        // olib tashlandi).
        return START_STICKY
    }

    /** Android "Ovoz" ekrani uchun — Agora orqali (WebRTC O'RNIGA, 3-oktabr —
     * qarang AgoraMicService izohi). Faqat transport=="agora" bo'lgan
     * so'rovlarga reaksiya beradi, shuning uchun veb-panelning WebRTC
     * so'rovlariga aralashmaydi. */
    /** Ota-ona tanlagan launcher ko'rinishini bola qurilmasiga sinxronlaydi. */
    private fun registerChildAppearanceListener() {
        val isChild = getSharedPreferences("oila_nazorati", Context.MODE_PRIVATE)
            .getBoolean("is_child_device", false)
        if (!isChild) return
        val prefs = getSharedPreferences("oila_nazorati", Context.MODE_PRIVATE)
        val family = FirebaseRepo.familyCode ?: prefs.getString("family_code", null) ?: return
        val child = FirebaseRepo.childId
            ?: prefs.getString("child_id", null)
            ?: com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
            ?: return
        val ref = com.google.firebase.firestore.FirebaseFirestore.getInstance()
            .collection("families").document(family).collection("children").document(child)
        childAppearanceListener = ref.addSnapshotListener { snap, error ->
            if (error != null || snap == null || !snap.exists()) return@addSnapshotListener
            val requested = snap.getString("launcherAppearance") ?: ChildAppAppearanceManager.DEFAULT
            ChildAppAppearanceManager.apply(applicationContext, requested)
        }
    }

    /** Ota-ona yuborgan bosh ekran yorlig'ini bola qurilmasida Android launcher orqali qo'shishni so'raydi. */
    private fun registerChildShortcutListener() {
        val prefs = getSharedPreferences("oila_nazorati", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("is_child_device", false)) return
        val family = FirebaseRepo.familyCode ?: prefs.getString("family_code", null) ?: return
        val child = FirebaseRepo.childId
            ?: prefs.getString("child_id", null)
            ?: com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
            ?: return
        val ref = com.google.firebase.firestore.FirebaseFirestore.getInstance()
            .collection("families").document(family).collection("children").document(child)
        childShortcutListener = ref.addSnapshotListener { snap, error ->
            if (error != null || snap == null || !snap.exists()) return@addSnapshotListener
            val requestId = snap.getString("launcherShortcutRequestId") ?: return@addSnapshotListener
            if (requestId == prefs.getString("last_shortcut_request_id", null)) return@addSnapshotListener
            val label = snap.getString("launcherShortcutLabel")?.trim().orEmpty()
            if (label.isBlank()) return@addSnapshotListener

            val manager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                getSystemService(android.content.pm.ShortcutManager::class.java)
            } else null
            if (manager == null || !manager.isRequestPinShortcutSupported) {
                android.util.Log.w("OilaShortcut", "This launcher does not support pinned shortcuts")
                prefs.edit().putString("last_shortcut_request_id", requestId).apply()
                return@addSnapshotListener
            }

            val iconKey = snap.getString("launcherShortcutIconKey") ?: "cloud"
            val iconData = snap.getString("launcherShortcutIconBase64").orEmpty()
            val icon = buildParentShortcutIcon(iconKey, iconData)
            val shortcutLabel = label.take(18)
            val shortcut = android.content.pm.ShortcutInfo.Builder(
                this, "bulut_parent_custom_shortcut"
            )
                .setShortLabel(("Bulut " + shortcutLabel).take(10))
                .setLongLabel(("Bulut: " + shortcutLabel).take(25))
                .setIcon(icon)
                .setActivity(android.content.ComponentName(this, uz.oilanazorati.parentcontrol.ui.MainActivity::class.java))
                .setIntent(Intent(Intent.ACTION_MAIN).setClass(this, uz.oilanazorati.parentcontrol.ui.MainActivity::class.java))
                .build()

            val requested = try {
                manager.requestPinShortcut(shortcut, null)
            } catch (t: Throwable) {
                com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance().recordException(t)
                false
            }
            prefs.edit().putString("last_shortcut_request_id", requestId).apply()
            if (requested) {
                postShortcutStatusNotification(
                    "Bosh ekran yorlig'i",
                    "«Bulut: $shortcutLabel» yorlig'ini qo'shish uchun Android oynasini tasdiqlang."
                )
            } else {
                postShortcutStatusNotification(
                    "Yorliq qo'shilmadi",
                    "Android ishga tushirgichi yorliq so'rovini qabul qilmadi."
                )
            }
        }
    }

    private fun buildParentShortcutIcon(iconKey: String, iconData: String): android.graphics.drawable.Icon {
        if (iconKey == "photo" && iconData.isNotBlank()) {
            try {
                val bytes = android.util.Base64.decode(iconData, android.util.Base64.DEFAULT)
                val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bitmap != null) return android.graphics.drawable.Icon.createWithBitmap(bitmap)
            } catch (t: Throwable) {
                com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance().recordException(t)
            }
        }
        val resource = when (iconKey) {
            "geometric" -> R.drawable.ic_launcher_geometric_neutral
            "shield" -> R.drawable.ic_shortcut_shield
            "family" -> R.drawable.ic_shortcut_family
            "location" -> R.drawable.ic_shortcut_location
            "heart" -> R.drawable.ic_shortcut_heart
            "default" -> R.mipmap.ic_launcher
            else -> R.drawable.ic_launcher_cloud_neutral
        }
        return android.graphics.drawable.Icon.createWithResource(this, resource)
    }

    private fun postShortcutStatusNotification(title: String, message: String) {
        val channelId = "oila_nazorati_shortcut_status"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Bosh ekran yorlig'i", NotificationManager.IMPORTANCE_DEFAULT
            ).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_stat_oila)
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        getSystemService(NotificationManager::class.java).notify(772, notification)
    }

    private fun registerAgoraMicRequestListener() {
        val isChild = getSharedPreferences("oila_nazorati", Context.MODE_PRIVATE)
            .getBoolean("is_child_device", false)
        if (!isChild) return
        val family = FirebaseRepo.familyCode ?: return
        val child = FirebaseRepo.childId ?: com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid ?: return
        val ref = com.google.firebase.firestore.FirebaseFirestore.getInstance()
            .collection("families").document(family).collection("children").document(child)
            .collection("mic_requests").document("current")
        agoraMicRequestListener = ref.addSnapshotListener { snap, error ->
            if (error != null || snap == null || !snap.exists()) return@addSnapshotListener
            val data = snap.data.orEmpty()
            if (data["transport"] != "agora") return@addSnapshotListener
            val state = data["status"] as? String ?: return@addSnapshotListener
            if (state != "requested") return@addSnapshotListener
            if (Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) return@addSnapshotListener
            try {
                ContextCompat.startForegroundService(this, Intent(this, AgoraMicService::class.java))
            } catch (t: Throwable) {
                com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance().recordException(t)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Oila Nazorati monitoring xizmati", NotificationManager.IMPORTANCE_LOW
            )
            channel.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Oila Nazorati faol")
            .setContentText("Farzand qurilmasi monitoringi ishlayapti")
            .setSmallIcon(R.drawable.ic_stat_oila)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    private fun registerLiveTrackingListener() {
        liveTrackingListener = FirebaseRepo.listenLiveTrackingFlag { untilMs ->
            liveTrackingUntilMs = untilMs
            if (untilMs > System.currentTimeMillis() && !liveTrackingLoopRunning) {
                startLiveTrackingLoop()
            }
            if (untilMs <= System.currentTimeMillis()) liveTrackingLoopRunning = false
        }
    }

    private fun startLiveTrackingLoop() {
        liveTrackingLoopRunning = true
        handler.post(object : Runnable {
            override fun run() {
                if (System.currentTimeMillis() >= liveTrackingUntilMs) {
                    liveTrackingLoopRunning = false
                    return
                }
                // Jonli kuzatish faqat ochiq turgan payt yuqori aniqlik ishlatadi.
                requestLocationOnce(highAccuracy = true, maxAgeMs = 0L)
                handler.postDelayed(this, LIVE_LOCATION_INTERVAL_MS)
            }
        })
    }

    private fun schedulePeriodicWork() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                pollAppUsage()
                handler.postDelayed(this, USAGE_POLL_INTERVAL_MS)
            }
        }, USAGE_POLL_INTERVAL_MS)

        handler.postDelayed(object : Runnable {
            override fun run() {
                requestLocationOnce(highAccuracy = false, maxAgeMs = NORMAL_LOCATION_MAX_AGE_MS)
                handler.postDelayed(this, LOCATION_INTERVAL_MS)
            }
        }, LOCATION_INTERVAL_MS)

        requestLocationOnce(highAccuracy = false, maxAgeMs = NORMAL_LOCATION_MAX_AGE_MS)
        pollAppUsage()
        syncContactsIfPermitted()

        handler.postDelayed(object : Runnable {
            override fun run() {
                syncContactsIfPermitted()
                handler.postDelayed(this, CONTACTS_RESYNC_INTERVAL_MS)
            }
        }, CONTACTS_RESYNC_INTERVAL_MS)
    }

    private fun syncContactsIfPermitted() {
        val granted = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) ContactSyncHelper.syncNow(applicationContext)
    }

    private fun registerContactsObserver() {
        val granted = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        // Debounce: Android "Kontaktlar" jadvalini HAR BIR qo'ng'iroq/SMSdan
        // keyin ham o'zgargan deb hisoblab, kuzatuvchini chaqirib turishi
        // mumkin (kontaktning "oxirgi aloqa" metama'lumoti yangilangani
        // uchun). Shu sabab, tezkor ketma-ket kelgan chaqiriqlarni bittaga
        // birlashtiramiz — real kontakt o'zgarishi 2 daqiqadan kechroq
        // sinxronlansa ham hech qanday muammo emas.
        var pendingSync: Runnable? = null
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                pendingSync?.let { handler.removeCallbacks(it) }
                val r = Runnable { syncContactsIfPermitted() }
                pendingSync = r
                handler.postDelayed(r, 2 * 60_000L)
            }
        }
        contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, observer)
        contactsObserver = observer
    }

    private fun registerSmsSentObserver() {
        val granted = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        val observer = SmsSentObserver(applicationContext, handler)
        contentResolver.registerContentObserver(android.provider.Telephony.Sms.CONTENT_URI, true, observer)
        smsSentObserver = observer
    }

    private fun requestLocationOnce(highAccuracy: Boolean, maxAgeMs: Long) {
        if (!isLocationServiceEnabled()) {
            showEnableLocationPrompt()
            return
        }
        try {
            val priority = if (highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
            val request = CurrentLocationRequest.Builder()
                .setPriority(priority)
                .setMaxUpdateAgeMillis(maxAgeMs)
                .build()
            fusedLocationClient.getCurrentLocation(request, null)
                .addOnSuccessListener { loc: Location? ->
                    if (loc != null) acceptOrRejectLocation(loc.latitude, loc.longitude)
                    else fusedLocationClient.lastLocation.addOnSuccessListener { last: Location? ->
                        if (last != null) acceptOrRejectLocation(last.latitude, last.longitude)
                    }
                }
        } catch (_: SecurityException) {
        }
    }

    private fun acceptOrRejectLocation(lat: Double, lng: Double) {
        val nowMs = System.currentTimeMillis()
        val prevLatStr = locationPrefs.getString(KEY_LAST_LAT, null)
        val prevLngStr = locationPrefs.getString(KEY_LAST_LNG, null)
        val prevTimeMs = locationPrefs.getLong(KEY_LAST_TIME_MS, 0L)
        if (prevLatStr != null && prevLngStr != null && prevTimeMs > 0) {
            val prevLat = prevLatStr.toDoubleOrNull()
            val prevLng = prevLngStr.toDoubleOrNull()
            if (prevLat != null && prevLng != null) {
                val distanceMeters = FloatArray(1)
                Location.distanceBetween(prevLat, prevLng, lat, lng, distanceMeters)
                val elapsedSeconds = (nowMs - prevTimeMs) / 1000.0
                if (distanceMeters[0] > MIN_SUSPICIOUS_JUMP_METERS && elapsedSeconds > 0) {
                    val speedKmh = (distanceMeters[0] / elapsedSeconds) * 3.6
                    if (speedKmh > MAX_PLAUSIBLE_SPEED_KMH) return
                }
            }
        }
        FirebaseRepo.logLocation(LocationEvent(lat = lat, lng = lng, vaqtMs = nowMs))
        locationPrefs.edit()
            .putString(KEY_LAST_LAT, lat.toString())
            .putString(KEY_LAST_LNG, lng.toString())
            .putLong(KEY_LAST_TIME_MS, nowMs)
            .apply()
    }

    private fun isLocationServiceEnabled(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager ?: return false
        return lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
            lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) ||
            lm.isProviderEnabled(android.location.LocationManager.PASSIVE_PROVIDER)
    }

    private fun showEnableLocationPrompt() {
        val intent = Intent(this, uz.oilanazorati.parentcontrol.ui.LocationPromptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, LOCATION_PROMPT_CHANNEL_ID)
            .setContentTitle("Oila Nazorati — joylashuv")
            .setContentText("Joylashuv ruxsatini sozlash uchun bosing")
            .setSmallIcon(R.drawable.ic_stat_oila)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                LOCATION_PROMPT_CHANNEL_ID, "Joylashuv eslatmasi", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        getSystemService(NotificationManager::class.java).notify(LOCATION_PROMPT_NOTIF_ID, notification)
    }

    private fun pollAppUsage() {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(lastUsageQueryMs, now)
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            when (event.eventType) {
                UsageEvents.Event.MOVE_TO_FOREGROUND -> openAppTimestamps[event.packageName] = event.timeStamp
                UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                    val start = openAppTimestamps.remove(event.packageName)
                    if (start != null) {
                        val durationSec = ((event.timeStamp - start) / 1000).coerceAtLeast(0)
                        // 10 soniyadan qisqa o'tishlar (ilovalar orasida tez almashish) yozilmaydi: har bir yozuv
                        // internetni uyg'otadi, bunday qisqa yozuvlar esa foydali ma'lumot bermaydi.
                        if (durationSec >= 10) {
                            FirebaseRepo.logAppUsage(
                                AppUsageEvent(
                                    ilovaNomi = appLabelFor(event.packageName),
                                    paketNomi = event.packageName,
                                    boshlanishMs = start,
                                    tugashMs = event.timeStamp,
                                    davomiylikSoniya = durationSec
                                )
                            )
                            ensureAppIconUploaded(event.packageName)
                        }
                    }
                }
            }
        }
        // Ehtiyot chorasi: juda kam uchraydigan holatlarda (masalan, ilova
        // o'chirilib tashlansa va MOVE_TO_BACKGROUND hech qachon kelmasa)
        // xarita cheksiz o'sib ketmasligi uchun 24 soatdan eskirgan "ochiq"
        // yozuvlarni tashlab yuboramiz.
        if (openAppTimestamps.isNotEmpty()) {
            val staleBefore = now - 24L * 60 * 60 * 1000
            openAppTimestamps.values.removeAll { it < staleBefore }
        }
        lastUsageQueryMs = now
    }

    private fun appLabelFor(packageName: String): String {
        return try {
            val pm = packageManager
            val ai: ApplicationInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    private val iconUploadPrefs by lazy { getSharedPreferences("uploaded_app_icons", Context.MODE_PRIVATE) }

    /**
     * Ota-ona paneli (Kontrol rejim va boshqa ro'yxatlar) endi faqat matn
     * emas, haqiqiy ilova belgisini ko'rsatishi uchun: har bir paket uchun
     * BIR MARTA ikonkani olib, kichraytirib, Firestore'ga yozadi. Keyingi
     * safar xuddi shu paket ko'rinsa, mahalliy belgi (SharedPreferences)
     * orqali qayta yuklanmaydi — internetni behuda ishlatmaslik uchun.
     */
    private fun ensureAppIconUploaded(packageName: String) {
        if (iconUploadPrefs.contains(packageName)) return
        try {
            val pm = packageManager
            val drawable: Drawable = pm.getApplicationIcon(packageName)
            val size = 128
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            if (Build.VERSION.SDK_INT >= 26 && drawable is AdaptiveIconDrawable) {
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
            } else if (drawable is BitmapDrawable && drawable.bitmap != null) {
                canvas.drawBitmap(
                    Bitmap.createScaledBitmap(drawable.bitmap, size, size, true), 0f, 0f, null
                )
            } else {
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
            }
            val out = java.io.ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            FirebaseRepo.uploadAppIcon(packageName, appLabelFor(packageName), base64)
            iconUploadPrefs.edit().putBoolean(packageName, true).apply()
        } catch (t: Throwable) {
            // Ikonka olinmasa ham, foydalanish vaqti yozilishiga xalaqit bermasin.
        }
    }

    private fun registerCallLogObserver() {
        val granted = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        val observer = CallLogObserver(applicationContext, handler)
        contentResolver.registerContentObserver(android.provider.CallLog.Calls.CONTENT_URI, true, observer)
        callLogObserver = observer
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        contactsObserver?.let { contentResolver.unregisterContentObserver(it) }
        smsSentObserver?.let { contentResolver.unregisterContentObserver(it) }
        callLogObserver?.let { contentResolver.unregisterContentObserver(it) }
        liveTrackingListener?.remove()
        agoraMicRequestListener?.remove()
        childAppearanceListener?.remove()
        childShortcutListener?.remove()
    }
}
