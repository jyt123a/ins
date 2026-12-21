package com.jyt.instasave

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import kotlin.math.abs

/**
 * 인스타그램 사용 감지 + 플로팅 팝업 + 저금 누적 포그라운드 서비스.
 *
 * 1초마다 UsageStatsManager.queryEvents 로 현재 포그라운드 앱을 확인해
 * com.instagram.android 이면 세션을 시작/유지하고 1초당 단가만큼 저금액을 쌓는다.
 * 인스타를 벗어나면(또는 화면이 꺼지면) 팝업을 숨기고 세션을 기록으로 남긴다.
 */
class InstaMonitorService : Service() {

    companion object {
        const val ACTION_START = "com.jyt.instasave.action.START"
        const val ACTION_STOP = "com.jyt.instasave.action.STOP"
        const val CHANNEL_ID = "insta_save_monitor"
        const val NOTIFICATION_ID = 1001
        const val INSTAGRAM_PACKAGE = "com.instagram.android"
        const val TICK_MS = 1000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences

    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var pillText: TextView? = null

    private var foregroundPackage: String? = null
    private var lastQueryEnd = 0L

    private var inSession = false
    private var sessionStartWall = 0L
    private var sessionSeconds = 0L
    private var sessionMilli = 0L

    private var ticking = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            try {
                tick()
            } catch (e: Exception) {
                // 감시가 한 번 실패해도 계속 돌아가게 둔다.
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = AppPrefs.get(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()
        prefs.edit().putBoolean(AppPrefs.KEY_MONITORING, true).apply()
        if (!ticking) {
            ticking = true
            lastQueryEnd = 0L
            handler.post(tickRunnable)
        }
        return START_STICKY
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "인스타 감시 상태",
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "인스타 저금통 감시 서비스가 켜져 있는 동안 표시돼요"
        channel.setShowBadge(false)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, InstaMonitorService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_coin)
            .setContentTitle("인스타 저금통이 감시 중이에요")
            .setContentText("인스타를 열면 시간과 저금액을 세고 있어요")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(R.drawable.ic_stat_coin, "감시 중지", stopPending)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    // ---------------------------------------------------------------- 감지

    /**
     * 최근 UsageEvents 에서 가장 마지막으로 포그라운드에 올라온 앱 패키지를 찾는다.
     * (activity resumed / move-to-foreground 이벤트 타입 = 1)
     * 8초 동안 새 이벤트가 없으면 직전 값을 유지한다.
     */
    @Suppress("DEPRECATION")
    private fun detectForegroundPackage(): String? {
        val usm = getSystemService(UsageStatsManager::class.java) ?: return foregroundPackage
        val now = System.currentTimeMillis()
        val begin = if (lastQueryEnd == 0L) {
            now - 60_000L
        } else {
            maxOf(lastQueryEnd - 1_000L, now - 8_000L)
        }
        return try {
            val events = usm.queryEvents(begin, now)
            val event = UsageEvents.Event()
            var lastPkg: String? = null
            var lastTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    val pkg = event.packageName
                    if (!pkg.isNullOrEmpty() && event.timeStamp >= lastTs) {
                        lastTs = event.timeStamp
                        lastPkg = pkg
                    }
                }
            }
            lastQueryEnd = now
            if (lastPkg != null) foregroundPackage = lastPkg
            foregroundPackage
        } catch (e: Exception) {
            foregroundPackage
        }
    }

    // ---------------------------------------------------------------- 1초 틱

    private fun tick() {
        AppPrefs.ensureToday(prefs)
        val pm = getSystemService(PowerManager::class.java)
        val screenOn = pm?.isInteractive ?: true
        val pkg = if (screenOn) detectForegroundPackage() else null
        val instaActive = screenOn && pkg == INSTAGRAM_PACKAGE

        if (instaActive) {
            if (!inSession) {
                inSession = true
                sessionStartWall = System.currentTimeMillis()
                sessionSeconds = 0L
                sessionMilli = 0L
                showOverlayIfPossible()
            }
            if (overlayView == null) showOverlayIfPossible()

            sessionSeconds += 1L
            val perSec = AppPrefs.milliWonPerSecond(prefs)
            sessionMilli += perSec

            val ed = prefs.edit()
            ed.putLong(
                AppPrefs.KEY_UNSETTLED_MILLI,
                prefs.getLong(AppPrefs.KEY_UNSETTLED_MILLI, 0L) + perSec
            )
            ed.putLong(
                AppPrefs.KEY_TODAY_SECONDS,
                prefs.getLong(AppPrefs.KEY_TODAY_SECONDS, 0L) + 1L
            )
            ed.putLong(
                AppPrefs.KEY_TODAY_MILLI,
                prefs.getLong(AppPrefs.KEY_TODAY_MILLI, 0L) + perSec
            )
            ed.putLong(
                AppPrefs.KEY_TOTAL_SECONDS,
                prefs.getLong(AppPrefs.KEY_TOTAL_SECONDS, 0L) + 1L
            )
            ed.apply()

            updateOverlayText()
        } else if (inSession) {
            endSession()
        }
    }

    private fun endSession() {
        val secs = sessionSeconds
        val milli = sessionMilli
        if (secs > 0L) {
            val entry = JSONObject()
                .put("t", "session")
                .put("ts", sessionStartWall)
                .put("sec", secs)
                .put("milli", milli)
            AppPrefs.addHistory(prefs, entry)
        }
        inSession = false
        sessionSeconds = 0L
        sessionMilli = 0L
        hideOverlay()
    }

    // ---------------------------------------------------------------- 플로팅 팝업

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showOverlayIfPossible() {
        if (overlayView != null) return
        if (!Settings.canDrawOverlays(this)) return
        try {
            val view = LayoutInflater.from(this).inflate(R.layout.view_floating_pill, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.TOP or Gravity.START
            params.x = dp(14)
            params.y = dp(84)
            view.setOnTouchListener(DragTouchListener(params))
            windowManager.addView(view, params)
            overlayView = view
            overlayParams = params
            pillText = view.findViewById(R.id.tvPillText)
            updateOverlayText()
        } catch (e: Exception) {
            overlayView = null
            overlayParams = null
            pillText = null
        }
    }

    private fun updateOverlayText() {
        val tv = pillText ?: return
        val won = AppPrefs.milliToWon(sessionMilli)
        tv.text = "📸 인스타 ${AppPrefs.formatClock(sessionSeconds)} · +${AppPrefs.formatWonSymbol(won)}"
    }

    private fun hideOverlay() {
        val view = overlayView
        overlayView = null
        overlayParams = null
        pillText = null
        if (view != null) {
            try {
                windowManager.removeViewImmediate(view)
            } catch (e: Exception) {
                // 이미 제거되었을 수 있음
            }
        }
    }

    /** 팝업을 드래그해서 옮기고, 살짝 탭하면 앱을 연다. */
    private inner class DragTouchListener(
        private val params: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var moved = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = maxOf(0, initialX + dx)
                    params.y = maxOf(0, initialY + dy)
                    val current = overlayView
                    if (current != null) {
                        try {
                            windowManager.updateViewLayout(current, params)
                        } catch (e: Exception) {
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val intent = Intent(this@InstaMonitorService, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        try {
                            startActivity(intent)
                        } catch (e: Exception) {
                        }
                    }
                    return true
                }
            }
            return false
        }
    }

    override fun onDestroy() {
        if (inSession) endSession()
        ticking = false
        handler.removeCallbacks(tickRunnable)
        hideOverlay()
        prefs.edit().putBoolean(AppPrefs.KEY_MONITORING, false).apply()
        super.onDestroy()
    }
}
