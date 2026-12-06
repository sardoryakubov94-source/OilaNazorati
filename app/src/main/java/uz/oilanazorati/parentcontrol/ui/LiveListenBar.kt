package uz.oilanazorati.parentcontrol.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import uz.oilanazorati.parentcontrol.R
import uz.oilanazorati.parentcontrol.service.LiveListenService
import uz.oilanazorati.parentcontrol.service.LiveListenState
import java.util.WeakHashMap

/**
 * Telegram'da musiqa pastda/tepada eshitilib turgandagi mini-panelga o'xshash:
 * [LiveListenService] faol bo'lgan paytda, ota-ona ilova ICHIDA QAYSI
 * bo'limda bo'lmasin (Ovoz ekranining o'zidan tashqari), tepada tor bir
 * panel chiqadi — bosilsa Ovoz ekraniga qaytaradi, ✕ bosilsa sessiyani
 * butunlay to'xtatadi. Shu orqali ota-ona ovozni tinglab turib, bir vaqtda
 * Screenshot yoki boshqa bo'limlarni ham ko'ra oladi.
 *
 * MUHIM: bu faqat ilova ICHIDAGI bo'limlar orasida o'tilganda davom etadi.
 * Ota-ona ilovadan butunlay chiqsa (Uy tugmasi, boshqa ilovaga o'tish,
 * so'nggi ilovalardan olib tashlash) — hech qanday Activity "started"
 * holatda qolmaydi, shu lahzada ovoz ham avtomatik to'xtaydi (pastda
 * [onActivityStopped]).
 *
 * [uz.oilanazorati.parentcontrol.util.PressFeedback] bilan bir xil andoza:
 * [Application.ActivityLifecycleCallbacks] orqali har bir ekranga o'rnatiladi.
 */
object LiveListenBar {
    private val handler = Handler(Looper.getMainLooper())
    private val bars = WeakHashMap<Activity, LinearLayout>()
    private val pollers = WeakHashMap<Activity, Runnable>()
    private var startedActivities = 0
    private lateinit var appBackgroundedRunnable: Runnable

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = attach(activity)
            override fun onActivityPaused(activity: Activity) = detach(activity)
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {
                startedActivities++
                handler.removeCallbacks(appBackgroundedRunnable)
            }
            override fun onActivityStopped(a: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) {
                    // Ikkita ekran orasidagi oddiy o'tishda yangisi onStart
                    // bo'lgandan KEYIN eskisi onStop bo'ladi — shu sabab bu
                    // hech qachon 0 ga tushmaydi. 0 ga tushishi faqat ilova
                    // butunlay fonga ketganini bildiradi. Kichik kechikish —
                    // ekran o'chib-yonishi kabi holatlarda ehtiyot chorasi.
                    handler.postDelayed(appBackgroundedRunnable, 800)
                }
            }
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                bars.remove(a)
                pollers.remove(a)
            }
        })
        appBackgroundedRunnable = Runnable {
            if (startedActivities == 0 && LiveListenState.phase != LiveListenState.Phase.IDLE) {
                LiveListenService.stop(app)
            }
        }
    }

    private fun attach(activity: Activity) {
        // Ovoz ekranining o'zida alohida to'liq UI bor — mini-panel shart emas.
        if (activity is AmbientListenActivity) return
        val contentRoot = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val poller = object : Runnable {
            override fun run() {
                render(activity, contentRoot)
                handler.postDelayed(this, 500)
            }
        }
        pollers[activity] = poller
        handler.post(poller)
    }

    private fun detach(activity: Activity) {
        pollers.remove(activity)?.let { handler.removeCallbacks(it) }
    }

    private fun render(activity: Activity, contentRoot: ViewGroup) {
        val active = LiveListenState.phase != LiveListenState.Phase.IDLE
        var bar = bars[activity]
        if (!active) {
            bar?.visibility = View.GONE
            return
        }
        if (bar == null) {
            bar = buildBar(activity)
            contentRoot.addView(
                bar,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
            )
            bars[activity] = bar
        }
        bar.visibility = View.VISIBLE
        (bar.getTag(R.id.live_listen_bar_label) as? TextView)?.text = LiveListenState.statusText
    }

    private fun buildBar(activity: Activity): LinearLayout {
        val d = activity.resources.displayMetrics.density
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(android.graphics.Color.parseColor("#E6C0392B"))
            setPadding((16 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
            elevation = 12 * d
            isClickable = true
            setOnClickListener {
                activity.startActivity(
                    Intent(activity, AmbientListenActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
            }
        }
        val dot = View(activity).apply {
            val size = (10 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = (12 * d).toInt() }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.WHITE)
            }
        }
        val label = TextView(activity).apply {
            text = LiveListenState.statusText
            setTextColor(android.graphics.Color.WHITE)
            textSize = 13.5f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.setTag(R.id.live_listen_bar_label, label)
        val close = TextView(activity).apply {
            text = "✕"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            setPadding((14 * d).toInt(), (6 * d).toInt(), (6 * d).toInt(), (6 * d).toInt())
            isClickable = true
            setOnClickListener { LiveListenService.stop(activity) }
        }
        bar.addView(dot)
        bar.addView(label)
        bar.addView(close)
        return bar
    }
}
