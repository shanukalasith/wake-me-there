package lk.wakeapp

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import lk.wakeapp.databinding.ActivityAlarmBinding
import java.lang.ref.WeakReference

/** Full-screen alarm shown over the lock screen. */
class AlarmActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_DISTANCE = "distance"
        const val EXTRA_WHY = "why"
        private var current: WeakReference<AlarmActivity>? = null
        fun closeIfOpen() { current?.get()?.finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val b = ActivityAlarmBinding.inflate(layoutInflater)
        setContentView(b.root)
        current = WeakReference(this)

        val trip = ActiveTrip.load(this)
        val why = intent.getStringExtra(EXTRA_WHY) ?: "NEAR"
        b.alarmTitle.text = (trip?.t("wakeUp", "Wake up!") ?: "Wake up!") + "\n" +
            if (why == "TIME") trip?.t("timeUp", "Backup time alarm") ?: "Backup time alarm"
            else trip?.t("stopNear", "Your stop is near") ?: "Your stop is near"
        b.alarmDestination.text = trip?.name?.substringBefore(',') ?: ""
        b.alarmDistance.text = intent.getStringExtra(EXTRA_DISTANCE) ?: ""
        b.dismissButton.text = trip?.t("awake", getString(R.string.stop_alarm)) ?: getString(R.string.stop_alarm)
        b.dismissButton.setOnClickListener { TrackingService.stop(this); finish() }

        b.snoozeButton.visibility = if (why == "NEAR") View.VISIBLE else View.GONE
        b.snoozeButton.text = trip?.t("snooze", "Snooze until next stop") ?: "Snooze until next stop"
        b.snoozeButton.setOnClickListener { TrackingService.snooze(this); finish() }

        val tell = trip?.let { Arrival.intent(it) }
        b.tellButton.visibility = if (tell != null) View.VISIBLE else View.GONE
        if (trip != null) b.tellButton.text = trip.t("tellArrived", "Tell {n} I've arrived")
            .replace("{n}", trip.contactName.ifBlank { trip.contactNumber })
        b.tellButton.setOnClickListener {
            TrackingService.stop(this)
            runCatching { startActivity(tell) }
            finish()
        }
        // Back button must not silently leave the alarm ringing.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {}
        })
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        super.onDestroy()
    }
}
