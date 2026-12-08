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
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Foreground service that follows the rider's location while the trip notification is shown,
 * and rings the alarm once they're inside the chosen distance of their stop.
 */
class TrackingService : Service() {

    data class State(
        val running: Boolean = false,
        val stop: Stop? = null,
        val radiusM: Int = 0,
        val distanceM: Double? = null,
        val ringing: Boolean = false,
    )

    companion object {
        const val ACTION_START = "lk.wakeapp.START"
        const val ACTION_STOP = "lk.wakeapp.STOP"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_LAT = "lat"
        private const val EXTRA_LON = "lon"
        private const val EXTRA_RADIUS = "radius"

        private const val CH_TRACK = "tracking"
        private const val CH_ALARM = "alarm_v1"
        private const val NOTIF_TRACK = 1
        private const val NOTIF_ALARM = 2
        private const val MAX_RING_MS = 5 * 60_000L

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state

        fun start(ctx: Context, stop: Stop, radiusM: Int) {
            val i = Intent(ctx, TrackingService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_NAME, stop.name).putExtra(EXTRA_LAT, stop.lat)
                .putExtra(EXTRA_LON, stop.lon).putExtra(EXTRA_RADIUS, radiusM)
            androidx.core.content.ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, TrackingService::class.java).setAction(ACTION_STOP))
        }
    }

    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var stop: Stop? = null
    private var radiusM = 500
    private var currentPlan: Geo.Plan? = null
    private var player: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var ringing = false

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { onLocation(it) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val s = Stop(
                    intent.getStringExtra(EXTRA_NAME) ?: "your stop",
                    intent.getDoubleExtra(EXTRA_LAT, 0.0),
                    intent.getDoubleExtra(EXTRA_LON, 0.0),
                )
                val r = intent.getIntExtra(EXTRA_RADIUS, 500)
                ActiveTrip.save(this, s, r)
                begin(s, r)
            }
            else -> {
                // Restarted by the system after being killed: resume the saved trip.
                val saved = ActiveTrip.load(this)
                if (saved == null) {
                    goForeground(buildTrackingNotification("Stopping…"))
                    shutdown()
                    return START_NOT_STICKY
                }
                begin(saved.first, saved.second)
            }
        }
        return START_REDELIVER_INTENT
    }

    private fun begin(s: Stop, r: Int) {
        stopRinging()
        stop = s
        radiusM = r
        currentPlan = null
        goForeground(buildTrackingNotification("Waiting for GPS…"))
        _state.value = State(running = true, stop = s, radiusM = r)
        requestUpdates(Geo.planFor(Double.MAX_VALUE).copy(intervalMs = 5_000, highAccuracy = true))
    }

    private fun goForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        ServiceCompat.startForeground(this, NOTIF_TRACK, n, type)
    }

    @Suppress("MissingPermission")
    private fun requestUpdates(plan: Geo.Plan) {
        if (plan == currentPlan) return
        currentPlan = plan
        fused.removeLocationUpdates(callback)
        val priority = if (plan.highAccuracy) Priority.PRIORITY_HIGH_ACCURACY
        else Priority.PRIORITY_BALANCED_POWER_ACCURACY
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
        val s = stop ?: return
        if (ringing) return
        val d = Geo.distanceMeters(loc.latitude, loc.longitude, s.lat, s.lon)
        _state.value = _state.value.copy(distanceM = d)

        if (d <= radiusM) {
            startRinging(d)
            return
        }
        nm().notify(NOTIF_TRACK, buildTrackingNotification("${Geo.format(d)} to go · alarm at ${Geo.format(radiusM.toDouble())}"))
        requestUpdates(Geo.planFor(d - radiusM))
    }

    // ---------------- Alarm ----------------

    private fun startRinging(distance: Double) {
        ringing = true
        fused.removeLocationUpdates(callback)
        _state.value = _state.value.copy(ringing = true, distanceM = distance)

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WakeApp:alarm")
            .apply { acquire(MAX_RING_MS + 10_000) }

        playSound()
        vibrate()

        val s = stop!!
        val full = PendingIntent.getActivity(
            this, 1,
            Intent(this, AlarmActivity::class.java)
                .putExtra(AlarmActivity.EXTRA_NAME, s.name)
                .putExtra(AlarmActivity.EXTRA_DISTANCE, Geo.format(distance))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, CH_ALARM)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Wake up! Your stop is near")
            .setContentText("${Geo.format(distance)} to ${s.name}")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .setOngoing(true)
            .addAction(0, "Stop alarm", stopPendingIntent())
            .build()
        nm().notify(NOTIF_ALARM, n)
        // Also try opening the alarm screen directly (works when the app is allowed to).
        runCatching { full.send() }

        handler.postDelayed({ shutdown() }, MAX_RING_MS)
    }

    private fun playSound() {
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        // Make sure the alarm stream is audible.
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        if (am.getStreamVolume(AudioManager.STREAM_ALARM) < max * 3 / 4) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, max * 3 / 4, 0) }
        }
        player = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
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
        val pattern = longArrayOf(0, 800, 400, 800, 400)
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        @Suppress("DEPRECATION")
        vibrator().vibrate(VibrationEffect.createWaveform(pattern, 1), attrs)
    }

    private fun stopRinging() {
        ringing = false
        handler.removeCallbacksAndMessages(null)
        player?.runCatching { stop(); release() }
        player = null
        runCatching { vibrator().cancel() }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        nm().cancel(NOTIF_ALARM)
    }

    private fun shutdown() {
        stopRinging()
        fused.removeLocationUpdates(callback)
        ActiveTrip.clear(this)
        stop = null
        _state.value = State()
        AlarmActivity.closeIfOpen()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopRinging()
        fused.removeLocationUpdates(callback)
        _state.value = State()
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
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CH_TRACK)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Going to ${stop?.name?.substringBefore(',') ?: "your stop"}")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Cancel trip", stopPendingIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createChannels() {
        val m = nm()
        m.createNotificationChannel(
            NotificationChannel(CH_TRACK, getString(R.string.channel_tracking), NotificationManager.IMPORTANCE_LOW)
        )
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
