package lk.wakeapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlin.math.max

/**
 * Foreground service that follows the rider while the trip notification is shown, so it keeps
 * working with the screen off. Gives an early "get ready" buzz, rings near the stop or at the
 * backup time, and supports snooze until the next stop.
 */
class TrackingService : Service() {

    enum class Why { NEAR, TIME }

    companion object {
        const val ACTION_START = "lk.wakeapp.START"
        const val ACTION_STOP = "lk.wakeapp.STOP"
        const val ACTION_SNOOZE = "lk.wakeapp.SNOOZE"
        private const val EXTRA_TRIP = "trip"

        private const val CH_TRACK = "tracking"
        private const val CH_ALARM = "alarm_v1"
        private const val CH_READY = "ready_v1"
        private const val NOTIF_TRACK = 1
        private const val NOTIF_ALARM = 2
        private const val NOTIF_READY = 3
        private const val MAX_RING_MS = 5 * 60_000L
        private const val SNOOZE_METERS = 300.0
        private const val SNOOZE_MS = 3 * 60_000L

        @Volatile var running = false; private set
        @Volatile var ringing = false; private set
        @Volatile var lastDistance: Double? = null; private set

        fun start(ctx: Context, trip: Trip) {
            val i = Intent(ctx, TrackingService::class.java).setAction(ACTION_START).putExtra(EXTRA_TRIP, trip.toJson())
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, TrackingService::class.java).setAction(ACTION_STOP))
        }

        fun snooze(ctx: Context) {
            ctx.startService(Intent(ctx, TrackingService::class.java).setAction(ACTION_SNOOZE))
        }
    }

    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var trip: Trip? = null
    private var currentPlan: Geo.Plan? = null
    private var player: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var warned = false
    private var snoozeFrom: Double? = null
    private var snoozeAt = 0L
    private var savedAlarmVolume = -1

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { onLocation(it) }
        }
    }

    private val backupCheck = object : Runnable {
        override fun run() {
            val t = trip ?: return
            if (!ringing && t.backupAt > 0 && System.currentTimeMillis() >= t.backupAt) {
                trip = t.copy(backupAt = 0)
                ActiveTrip.save(this@TrackingService, trip!!)
                startRinging(lastDistance, Why.TIME)
            }
            handler.postDelayed(this, 10_000)
        }
    }
    private val ringTimeout = Runnable { shutdown() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            ACTION_SNOOZE -> { doSnooze(); return START_STICKY }
            ACTION_START -> {
                val t = intent.getStringExtra(EXTRA_TRIP)?.let { runCatching { Trip.fromJson(it) }.getOrNull() }
                if (t == null) { goForeground(buildTrackingNotification("…")); shutdown(); return START_NOT_STICKY }
                ActiveTrip.save(this, t)
                begin(t)
            }
            else -> {
                // Restarted by the system after being killed: resume the saved trip.
                val saved = ActiveTrip.load(this)
                if (saved == null) {
                    goForeground(buildTrackingNotification("…"))
                    shutdown()
                    return START_NOT_STICKY
                }
                begin(saved)
            }
        }
        return START_STICKY
    }

    private fun begin(t: Trip) {
        stopRinging()
        trip = t
        warned = false
        snoozeFrom = null
        currentPlan = null
        lastDistance = null
        running = true
        goForeground(buildTrackingNotification(t.t("waitingGps", "Waiting for GPS…")))
        requestUpdates(Geo.Plan(5_000, true))
        handler.removeCallbacks(backupCheck)
        handler.post(backupCheck)
        warnIfLowBattery(t)
    }

    private fun warnIfLowBattery(t: Trip) {
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (level in 1..19 && !bm.isCharging) {
            nm().notify(NOTIF_READY, NotificationCompat.Builder(this, CH_READY)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(t.t("lowBattery", "Battery is {p}%. Plug in so the alarm doesn't stop.").replace("{p}", "$level"))
                .setAutoCancel(true).build())
        }
    }

    private fun goForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        ServiceCompat.startForeground(this, NOTIF_TRACK, n, type)
    }

    @Suppress("MissingPermission")
    private fun requestUpdates(plan: Geo.Plan) {
        if (plan == currentPlan) return
        currentPlan = plan
        fused.removeLocationUpdates(callback)
        val priority = if (plan.highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
        val req = LocationRequest.Builder(priority, plan.intervalMs)
            .setMinUpdateIntervalMillis(plan.intervalMs / 2)
            .setWaitForAccurateLocation(false)
            .build()
        try {
            fused.requestLocationUpdates(req, callback, Looper.getMainLooper())
        } catch (e: SecurityException) {
            shutdown()
        }
    }

    private fun onLocation(loc: Location) {
        val t = trip ?: return
        val d = Geo.distanceMeters(loc.latitude, loc.longitude, t.lat, t.lon)
        lastDistance = d
        if (ringing) return

        val preD = max(2000.0, t.radiusM + 1000.0)
        if (t.early && !warned && d <= preD && d > t.radiusM) {
            warned = true
            earlyWarning(t, d)
        }
        if (d <= preD) warned = true

        val sf = snoozeFrom
        if (sf != null) {
            if (d <= sf - SNOOZE_METERS || System.currentTimeMillis() - snoozeAt > SNOOZE_MS) {
                snoozeFrom = null
                startRinging(d, Why.NEAR)
            } else requestUpdates(Geo.Plan(3_000, true))
            return
        }
        if (d <= t.radiusM) { startRinging(d, Why.NEAR); return }

        nm().notify(NOTIF_TRACK, buildTrackingNotification(
            "${Geo.format(d)} · " + t.t("alarmAt", "Alarm at {d}").replace("{d}", Geo.format(t.radiusM.toDouble()))))
        requestUpdates(Geo.planFor(d - t.radiusM))
    }

    private fun earlyWarning(t: Trip, d: Double) {
        val text = t.t("getReady", "Get ready, {d} to go").replace("{d}", Geo.format(d))
        nm().notify(NOTIF_READY, NotificationCompat.Builder(this, CH_READY)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(text)
            .setContentText(t.name.substringBefore(','))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true).build())
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        @Suppress("DEPRECATION")
        vibrator().vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300), -1), attrs)
    }

    // ---------------- Alarm ----------------

    private fun startRinging(distance: Double?, why: Why) {
        val t = trip ?: return
        ringing = true
        fused.removeLocationUpdates(callback)
        currentPlan = null

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WakeApp:alarm")
            .apply { acquire(MAX_RING_MS + 10_000) }

        if (!t.vibrateOnly) playSound(t.volume)
        vibrate()

        val full = PendingIntent.getActivity(
            this, 1,
            Intent(this, AlarmActivity::class.java)
                .putExtra(AlarmActivity.EXTRA_DISTANCE, distance?.let { Geo.format(it) } ?: "")
                .putExtra(AlarmActivity.EXTRA_WHY, why.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = t.t("wakeUp", "Wake up!") + " " +
            if (why == Why.TIME) t.t("timeUp", "Backup time alarm") else t.t("stopNear", "Your stop is near")
        val n = NotificationCompat.Builder(this, CH_ALARM)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText((distance?.let { Geo.format(it) + " · " } ?: "") + t.name.substringBefore(','))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .setOngoing(true)
            .addAction(0, t.t("awake", "Stop alarm"), stopPendingIntent())
            .build()
        nm().notify(NOTIF_ALARM, n)
        runCatching { full.send() }

        handler.removeCallbacks(ringTimeout)
        handler.postDelayed(ringTimeout, MAX_RING_MS)
    }

    private fun doSnooze() {
        if (!ringing) return
        snoozeFrom = lastDistance ?: (trip?.radiusM?.toDouble() ?: 0.0)
        snoozeAt = System.currentTimeMillis()
        stopRinging()
        AlarmActivity.closeIfOpen()
        val t = trip ?: return
        nm().notify(NOTIF_TRACK, buildTrackingNotification(t.t("snoozed", "Snoozed. It will ring again soon.")))
        requestUpdates(Geo.Plan(3_000, true))
    }

    private fun playSound(volume: Int) {
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
        val target = (max * volume / 100).coerceIn(1, max)
        runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0) }
        player = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(this@TrackingService, uri)
                isLooping = true
                prepare()
                start()
            }
        }.getOrNull()
    }

    private fun vibrator(): Vibrator =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        else @Suppress("DEPRECATION") (getSystemService(VIBRATOR_SERVICE) as Vibrator)

    private fun vibrate() {
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        @Suppress("DEPRECATION")
        vibrator().vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 400, 800, 400), 1), attrs)
    }

    private fun stopRinging() {
        ringing = false
        handler.removeCallbacks(ringTimeout)
        player?.runCatching { stop(); release() }
        player = null
        if (savedAlarmVolume >= 0) {
            runCatching { (getSystemService(AUDIO_SERVICE) as AudioManager).setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0) }
            savedAlarmVolume = -1
        }
        runCatching { vibrator().cancel() }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        nm().cancel(NOTIF_ALARM)
    }

    private fun shutdown() {
        stopRinging()
        handler.removeCallbacksAndMessages(null)
        fused.removeLocationUpdates(callback)
        ActiveTrip.clear(this)
        trip = null
        running = false
        lastDistance = null
        AlarmActivity.closeIfOpen()
        nm().cancel(NOTIF_READY)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopRinging()
        handler.removeCallbacksAndMessages(null)
        fused.removeLocationUpdates(callback)
        running = false
        super.onDestroy()
    }

    // ---------------- Notifications ----------------

    private fun nm() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    private fun stopPendingIntent(): PendingIntent = PendingIntent.getService(
        this, 2, Intent(this, TrackingService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun buildTrackingNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val t = trip
        return NotificationCompat.Builder(this, CH_TRACK)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(t?.let { it.t("to", "to {s}").replace("{s}", it.name.substringBefore(',')) } ?: getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, t?.t("cancelTrip", "Cancel trip") ?: "Cancel trip", stopPendingIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createChannels() {
        val m = nm()
        m.createNotificationChannel(NotificationChannel(CH_TRACK, getString(R.string.channel_tracking), NotificationManager.IMPORTANCE_LOW))
        m.createNotificationChannel(NotificationChannel(CH_READY, getString(R.string.channel_ready), NotificationManager.IMPORTANCE_HIGH))
        m.createNotificationChannel(
            NotificationChannel(CH_ALARM, getString(R.string.channel_alarm), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // the service plays the looping alarm itself
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setBypassDnd(true)
            }
        )
    }
}
