package com.focus001

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

class FocusOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var reminderView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private val timerHandler = Handler(Looper.getMainLooper())
    private var focusedDurationBeforeCurrentRunMs = 0L
    private var currentFocusRunStartElapsedRealtime = 0L
    private var lastRestEndElapsedRealtime = 0L
    private var isResting = false
    private var timerRunning = false
    private var reminderShowing = false
    private var reminderShownCount = 0

    private val timerTick = object : Runnable {
        override fun run() {
            updateTimerTexts()
            if (timerRunning) {
                timerHandler.postDelayed(this, ONE_SECOND_MS)
            }
        }
    }

    private val restReminderTick = Runnable {
        runCatching {
            showRestReminder()
        }.onFailure { throwable ->
            Log.e(TAG, "Rest reminder tick failed", throwable)
            reminderShowing = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        Log.d(TAG, "FocusOverlayService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission missing, stopping service")
            Toast.makeText(this, R.string.overlay_permission_missing, Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        if (overlayView == null) {
            startTimers()
            showOverlay()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.d(TAG, "FocusOverlayService destroyed")
        cancelRestReminders()
        stopTimers()
        removeOverlay()
        super.onDestroy()
    }

    private fun showOverlay() {
        val view = LayoutInflater.from(this).inflate(R.layout.view_focus_overlay, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = getSavedOverlayX()
            y = getSavedOverlayY()
        }

        view.findViewById<Button>(R.id.endButton).setOnClickListener {
            stopSelf()
        }

        val startRestButton = view.findViewById<Button>(R.id.startRestButton)
        startRestButton.setOnClickListener {
            if (isResting) {
                finishRest(startRestButton)
            } else {
                startRest(startRestButton)
            }
        }

        val dragHandle = view.findViewById<View>(R.id.dragHandle)
        dragHandle.setOnTouchListener(OverlayDragTouchListener(params))

        overlayView = view
        overlayParams = params
        updateTimerTexts()
        windowManager.addView(view, params)
        view.post {
            clampOverlayIntoScreen(view, params)
        }
    }

    private fun removeOverlay() {
        overlayView?.let { view ->
            runCatching {
                windowManager.removeView(view)
            }
        }
        overlayView = null
        overlayParams = null
    }

    private fun startTimers() {
        val now = SystemClock.elapsedRealtime()
        focusedDurationBeforeCurrentRunMs = 0L
        currentFocusRunStartElapsedRealtime = now
        lastRestEndElapsedRealtime = now
        isResting = false
        timerRunning = true
        timerHandler.removeCallbacks(timerTick)
        timerTick.run()
    }

    private fun stopTimers() {
        timerRunning = false
        timerHandler.removeCallbacks(timerTick)
    }

    private fun updateTimerTexts() {
        val view = overlayView ?: return
        val now = SystemClock.elapsedRealtime()
        val focusedDurationMs = if (isResting) {
            focusedDurationBeforeCurrentRunMs
        } else {
            focusedDurationBeforeCurrentRunMs + (now - currentFocusRunStartElapsedRealtime)
        }
        val afterRestDurationMs = if (isResting) {
            0L
        } else {
            now - lastRestEndElapsedRealtime
        }
        val totalSeconds = (focusedDurationMs / ONE_SECOND_MS).coerceAtLeast(0)
        val afterRestSeconds = (afterRestDurationMs / ONE_SECOND_MS).coerceAtLeast(0)
        view.findViewById<TextView>(R.id.totalTimeText).text = getString(
            R.string.total_time_format,
            formatDuration(totalSeconds)
        )
        val afterRestText = view.findViewById<TextView>(R.id.afterRestText)
        if (isResting) {
            afterRestText.text = getString(R.string.resting_status)
            afterRestText.setTextColor(getColor(R.color.overlay_resting_text))
        } else {
            afterRestText.text = getString(
                R.string.after_rest_format,
                formatDuration(afterRestSeconds)
            )
            afterRestText.setTextColor(getColor(R.color.overlay_text_secondary))
        }
    }

    private fun startRest(startRestButton: Button) {
        val now = SystemClock.elapsedRealtime()
        focusedDurationBeforeCurrentRunMs += now - currentFocusRunStartElapsedRealtime
        isResting = true
        reminderShownCount = 0
        reminderShowing = false
        removeReminderView()
        startRestButton.text = getString(R.string.end_rest)
        startRestButton.setBackgroundResource(R.drawable.bg_button_return)
        Toast.makeText(this, R.string.rest_started, Toast.LENGTH_SHORT).show()
        updateTimerTexts()
        Log.d(TAG, "Rest started")
        scheduleNextRestReminder()
    }

    private fun finishRest(startRestButton: Button) {
        val now = SystemClock.elapsedRealtime()
        isResting = false
        cancelRestReminders()
        currentFocusRunStartElapsedRealtime = now
        lastRestEndElapsedRealtime = now
        startRestButton.text = getString(R.string.start_rest)
        startRestButton.setBackgroundResource(R.drawable.bg_button_rest)
        Toast.makeText(this, R.string.rest_finished, Toast.LENGTH_SHORT).show()
        updateTimerTexts()
        Log.d(TAG, "Rest finished")
    }

    private fun scheduleNextRestReminder() {
        if (!isResting || reminderShowing) return
        timerHandler.removeCallbacks(restReminderTick)
        val delayMs = when (reminderShownCount) {
            0 -> FIRST_REMINDER_DELAY_MS
            1 -> SECOND_REMINDER_DELAY_MS
            2 -> THIRD_REMINDER_DELAY_MS
            else -> REPEATING_REMINDER_DELAY_MS
        }
        Log.d(TAG, "Scheduling rest reminder: count=$reminderShownCount delayMs=$delayMs")
        timerHandler.postDelayed(restReminderTick, delayMs)
    }

    private fun cancelRestReminders() {
        timerHandler.removeCallbacks(restReminderTick)
        reminderShowing = false
        reminderShownCount = 0
        removeReminderView()
        Log.d(TAG, "Rest reminders canceled")
    }

    private fun showRestReminder() {
        if (!isResting || reminderShowing) {
            Log.d(TAG, "Skip rest reminder: isResting=$isResting reminderShowing=$reminderShowing")
            return
        }

        Log.d(TAG, "Showing rest reminder overlay")
        runCatching {
            val view = LayoutInflater.from(this).inflate(R.layout.activity_rest_reminder, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            view.setOnClickListener {
                dismissRestReminderOverlay(scheduleNext = true)
            }

            reminderView = view
            reminderShowing = true
            windowManager.addView(view, params)
            reminderShownCount += 1
            vibrateForReminder()
            Log.d(TAG, "Rest reminder overlay shown: count=$reminderShownCount")
        }.onFailure {
            Log.e(TAG, "Failed to show rest reminder overlay", it)
            removeReminderView()
            reminderShowing = false
        }
    }

    private fun dismissRestReminderOverlay(scheduleNext: Boolean) {
        Log.d(TAG, "Dismissing rest reminder overlay, scheduleNext=$scheduleNext")
        removeReminderView()
        reminderShowing = false
        if (scheduleNext && isResting) {
            scheduleNextRestReminder()
        }
    }

    private fun removeReminderView() {
        reminderView?.let { view ->
            runCatching {
                windowManager.removeView(view)
            }.onFailure {
                Log.w(TAG, "Failed to remove rest reminder overlay", it)
            }
        }
        reminderView = null
    }

    private fun vibrateForReminder() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as Vibrator
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(
                        REMINDER_VIBRATION_DURATION_MS,
                        VibrationEffect.DEFAULT_AMPLITUDE
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(REMINDER_VIBRATION_DURATION_MS)
            }
            Log.d(TAG, "Reminder vibration requested")
        }.onFailure {
            Log.w(TAG, "Reminder vibration failed", it)
        }
    }

    private fun formatDuration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return "%02d:%02d:%02d".format(hours, minutes, seconds)
    }

    private fun snapOverlayToHorizontalEdge(view: View, params: WindowManager.LayoutParams) {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val viewWidth = view.width.takeIf { it > 0 } ?: view.measuredWidth
        val viewHeight = view.height.takeIf { it > 0 } ?: view.measuredHeight
        val centerX = params.x + viewWidth / 2

        params.x = if (centerX < screenWidth / 2) {
            0
        } else {
            (screenWidth - viewWidth).coerceAtLeast(0)
        }
        params.y = params.y.coerceIn(0, (screenHeight - viewHeight).coerceAtLeast(0))

        runCatching {
            windowManager.updateViewLayout(view, params)
            saveOverlayPosition(params.x, params.y)
        }.onFailure {
            Log.w(TAG, "Failed to snap overlay", it)
        }
    }

    private fun clampOverlayIntoScreen(view: View, params: WindowManager.LayoutParams) {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val viewWidth = view.width.takeIf { it > 0 } ?: view.measuredWidth
        val viewHeight = view.height.takeIf { it > 0 } ?: view.measuredHeight
        val clampedX = params.x.coerceIn(0, (screenWidth - viewWidth).coerceAtLeast(0))
        val clampedY = params.y.coerceIn(0, (screenHeight - viewHeight).coerceAtLeast(0))
        if (clampedX == params.x && clampedY == params.y) return

        params.x = clampedX
        params.y = clampedY
        runCatching {
            windowManager.updateViewLayout(view, params)
            saveOverlayPosition(params.x, params.y)
        }.onFailure {
            Log.w(TAG, "Failed to clamp overlay", it)
        }
    }

    private fun saveOverlayPosition(x: Int, y: Int) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_OVERLAY_X, x)
            .putInt(PREF_OVERLAY_Y, y)
            .apply()
    }

    private fun getSavedOverlayX(): Int {
        return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(PREF_OVERLAY_X, DEFAULT_OVERLAY_X)
    }

    private fun getSavedOverlayY(): Int {
        return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(PREF_OVERLAY_Y, DEFAULT_OVERLAY_Y)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_focus)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private inner class OverlayDragTouchListener(
        private val params: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var downRawX = 0f
        private var downRawY = 0f

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val currentOverlayView = overlayView ?: return false
            return when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (event.rawX - downRawX).toInt()
                    params.y = startY + (event.rawY - downRawY).toInt()
                    windowManager.updateViewLayout(currentOverlayView, params)
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    snapOverlayToHorizontalEdge(currentOverlayView, params)
                    true
                }
                else -> false
            }
        }
    }

    companion object {
        const val TAG = "Focus001Overlay"
        const val CHANNEL_ID = "focus_overlay"
        const val NOTIFICATION_ID = 100
        const val ONE_SECOND_MS = 1000L
        const val FIRST_REMINDER_DELAY_MS = 5 * 60 * 1000L
        const val SECOND_REMINDER_DELAY_MS = 3 * 60 * 1000L
        const val THIRD_REMINDER_DELAY_MS = 2 * 60 * 1000L
        const val REPEATING_REMINDER_DELAY_MS = 60 * 1000L
        const val REMINDER_VIBRATION_DURATION_MS = 450L
        const val PREFS_NAME = "focus_overlay"
        const val PREF_OVERLAY_X = "overlay_x"
        const val PREF_OVERLAY_Y = "overlay_y"
        const val DEFAULT_OVERLAY_X = 48
        const val DEFAULT_OVERLAY_Y = 160
    }
}
