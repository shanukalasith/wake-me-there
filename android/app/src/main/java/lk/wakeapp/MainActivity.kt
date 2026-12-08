package lk.wakeapp

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.launch
import lk.wakeapp.databinding.ActivityMainBinding
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var saved: SavedStops
    private var myLocation: MyLocationNewOverlay? = null
    private var marker: Marker? = null
    private var circle: Polygon? = null
    private var destination: Stop? = null
    private var running = false

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                res[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            ) {
                enableMyLocation()
                if (pendingStart) startTrip()
            } else {
                pendingStart = false
                Toast.makeText(this, "Location permission is needed to know when you're near your stop", Toast.LENGTH_LONG).show()
            }
        }
    private var pendingStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().apply {
            load(applicationContext, getSharedPreferences("osmdroid", MODE_PRIVATE))
            userAgentValue = packageName
        }
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        saved = SavedStops(this)

        setupMap()
        setupControls()
        observeService()

        if (hasLocationPermission()) enableMyLocation()
        else permissionLauncher.launch(locationPermissions())
    }

    // ---------------- Map ----------------

    private fun setupMap() = with(b.map) {
        setTileSource(TileSourceFactory.MAPNIK)
        setMultiTouchControls(true)
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        controller.setZoom(12.0)
        controller.setCenter(GeoPoint(6.9271, 79.8612)) // Colombo until GPS is known

        overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint?) = false
            override fun longPressHelper(p: GeoPoint?): Boolean {
                if (p == null || running) return false
                val pin = Stop("Dropped pin", p.latitude, p.longitude)
                setDestination(pin, recenter = false)
                lifecycleScope.launch {
                    PlaceSearch.nameFor(p.latitude, p.longitude)?.let { name ->
                        if (destination == pin) setDestination(pin.copy(name = name), recenter = false)
                    }
                }
                return true
            }
        }))
    }

    @SuppressLint("MissingPermission")
    private fun enableMyLocation() {
        if (myLocation != null) return
        val overlay = MyLocationNewOverlay(GpsMyLocationProvider(this), b.map)
        overlay.enableMyLocation()
        b.map.overlays.add(overlay)
        myLocation = overlay
        if (destination == null) {
            LocationServices.getFusedLocationProviderClient(this).lastLocation.addOnSuccessListener { loc ->
                if (loc != null && destination == null) {
                    b.map.controller.animateTo(GeoPoint(loc.latitude, loc.longitude), 15.0, 800L)
                }
            }
        }
    }

    private fun setDestination(stop: Stop, recenter: Boolean = true) {
        destination = stop
        val point = GeoPoint(stop.lat, stop.lon)
        marker?.let { b.map.overlays.remove(it) }
        marker = Marker(b.map).apply {
            position = point
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            title = stop.name
        }
        b.map.overlays.add(marker)
        drawCircle()
        if (recenter) b.map.controller.animateTo(point, 15.0, 800L)
        b.destinationText.text = stop.name.substringBefore(',')
        b.startButton.isEnabled = true
        b.saveButton.isEnabled = true
        b.map.invalidate()
    }

    private fun drawCircle() {
        val d = destination ?: return
        circle?.let { b.map.overlays.remove(it) }
        circle = Polygon(b.map).apply {
            points = Polygon.pointsAsCircle(GeoPoint(d.lat, d.lon), radius().toDouble())
            fillPaint.color = Color.argb(50, 11, 110, 79)
            outlinePaint.color = Color.argb(180, 11, 110, 79)
            outlinePaint.strokeWidth = 4f
            setOnClickListener { _, _, _ -> false }
        }
        b.map.overlays.add(1, circle)
        b.map.invalidate()
    }

    // ---------------- Controls ----------------

    private fun radius() = b.radiusSlider.value.toInt()

    private fun setupControls() {
        b.radiusSlider.value = prefs.getInt("radius", 500).toFloat().coerceIn(200f, 5000f)
        updateRadiusLabel()
        b.radiusSlider.addOnChangeListener { _, _, _ ->
            updateRadiusLabel()
            drawCircle()
            prefs.edit().putInt("radius", radius()).apply()
        }

        b.searchButton.setOnClickListener { doSearch() }
        b.searchInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) { doSearch(); true } else false
        }
        b.myLocationButton.setOnClickListener {
            myLocation?.myLocation?.let { b.map.controller.animateTo(it, 16.0, 600L) }
                ?: Toast.makeText(this, "Finding your location…", Toast.LENGTH_SHORT).show()
        }
        b.startButton.setOnClickListener {
            if (running) TrackingService.stop(this) else startTrip()
        }
        b.saveButton.setOnClickListener { saveCurrentStop() }
        b.savedButton.setOnClickListener { showSavedStops() }
    }

    private fun updateRadiusLabel() {
        b.radiusLabel.text = "Wake me ${Geo.format(radius().toDouble())} before my stop"
    }

    private fun doSearch() {
        val q = b.searchInput.text.toString().trim()
        if (q.isEmpty() || running) return
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(b.searchInput.windowToken, 0)
        val here = myLocation?.myLocation ?: b.map.mapCenter.let { GeoPoint(it.latitude, it.longitude) }
        lifecycleScope.launch {
            val results = runCatching { PlaceSearch.search(q, here.latitude, here.longitude) }
            results.onFailure {
                Toast.makeText(this@MainActivity, "Search failed. Check your internet connection.", Toast.LENGTH_LONG).show()
            }
            val list = results.getOrNull() ?: return@launch
            if (list.isEmpty()) {
                Toast.makeText(this@MainActivity, "No places found. Try another name, or long-press the map.", Toast.LENGTH_LONG).show()
                return@launch
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Choose your stop")
                .setItems(list.map { it.name }.toTypedArray()) { _, i -> setDestination(list[i]) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun saveCurrentStop() {
        val d = destination ?: return
        val input = android.widget.EditText(this).apply {
            setText(d.name.substringBefore(','))
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Save stop as")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { d.name }
                saved.add(d.copy(name = name))
                Toast.makeText(this, "Saved \"$name\"", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSavedStops() {
        val list = saved.all()
        if (list.isEmpty()) {
            Toast.makeText(this, "No saved stops yet. Pick a stop and tap Save stop.", Toast.LENGTH_LONG).show()
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Saved stops (long-press to delete)")
            .setItems(list.map { it.name }.toTypedArray()) { _, i -> if (!running) setDestination(list[i]) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.listView.setOnItemLongClickListener { _, _, i, _ ->
                AlertDialog.Builder(this)
                    .setMessage("Delete \"${list[i].name}\"?")
                    .setPositiveButton("Delete") { _, _ -> saved.remove(list[i]); dialog.dismiss() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                true
            }
        }
        dialog.show()
    }

    // ---------------- Starting a trip ----------------

    private fun startTrip() {
        val d = destination ?: return
        if (!hasLocationPermission() || !hasNotificationPermission()) {
            pendingStart = true
            permissionLauncher.launch(locationPermissions())
            return
        }
        pendingStart = false
        if (!canShowFullScreen()) {
            AlertDialog.Builder(this)
                .setTitle("Allow the alarm screen")
                .setMessage("So the alarm can appear over your lock screen, please allow \"full screen notifications\" for this app.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Start anyway") { _, _ -> launchService(d) }
                .show()
            return
        }
        launchService(d)
    }

    private fun launchService(d: Stop) {
        TrackingService.start(this, d, radius())
        maybeAskBatteryExemption()
    }

    /** Some phones (Xiaomi, Samsung, Oppo…) kill background apps; ask once to be exempted. */
    private fun maybeAskBatteryExemption() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName) || prefs.getBoolean("asked_battery", false)) return
        prefs.edit().putBoolean("asked_battery", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Keep the alarm reliable")
            .setMessage("Some phones stop apps in the background to save battery, which could stop your alarm. In the next screen, find \"${getString(R.string.app_name)}\" and choose \"Don't optimise\" / \"Unrestricted\".")
            .setPositiveButton("Open settings") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun canShowFullScreen(): Boolean =
        Build.VERSION.SDK_INT < 34 ||
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).canUseFullScreenIntent()

    private fun locationPermissions(): Array<String> {
        val p = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        return p.toTypedArray()
    }

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasNotificationPermission() =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    // ---------------- Service state -> UI ----------------

    private fun observeService() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TrackingService.state.collect { s ->
                    running = s.running
                    if (s.running && s.stop != null) {
                        if (destination != s.stop) {
                            b.radiusSlider.value = s.radiusM.toFloat().coerceIn(200f, 5000f)
                            setDestination(s.stop)
                        }
                        b.statusText.visibility = android.view.View.VISIBLE
                        b.statusText.text = when {
                            s.ringing -> "Alarm ringing!"
                            s.distanceM != null -> "Tracking · ${Geo.format(s.distanceM)} to go. You can lock your phone."
                            else -> "Tracking · waiting for GPS…"
                        }
                        b.startButton.text = getString(R.string.stop)
                        b.startButton.isEnabled = true
                    } else {
                        b.statusText.visibility = android.view.View.GONE
                        b.startButton.text = getString(R.string.start)
                        b.startButton.isEnabled = destination != null
                    }
                    b.radiusSlider.isEnabled = !s.running
                    b.searchInput.isEnabled = !s.running
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        b.map.onResume()
        myLocation?.enableMyLocation()
    }

    override fun onPause() {
        myLocation?.disableMyLocation()
        b.map.onPause()
        super.onPause()
    }
}
