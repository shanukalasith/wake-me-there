package lk.wakeapp

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import lk.wakeapp.databinding.ActivityAlarmBinding
import java.lang.ref.WeakReference

/** Full-screen alarm shown over the lock screen. */
class AlarmActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NAME = "name"
        const val EXTRA_DISTANCE = "distance"
        private var current: WeakReference<AlarmActivity>? = null
        fun closeIfOpen() { current?.get()?.finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val b = ActivityAlarmBinding.inflate(layoutInflater)
        setContentView(b.root)
        current = WeakReference(this)

        b.alarmDestination.text = intent.getStringExtra(EXTRA_NAME)?.substringBefore(',')
        b.alarmDistance.text = intent.getStringExtra(EXTRA_DISTANCE)?.let { "$it away" }
        b.dismissButton.setOnClickListener {
            TrackingService.stop(this)
            finish()
        }
        // Back button must not silently leave the alarm ringing.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { /* ignore; use the big button */ }
        })
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        super.onDestroy()
    }
}
