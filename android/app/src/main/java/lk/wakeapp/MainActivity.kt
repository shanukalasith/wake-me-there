package lk.wakeapp

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Shows the web app (bundled in the APK) and gives it native powers through `window.Android`:
 * background tracking and a lock-screen alarm, Google sign-in, sharing and opening other apps.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        private const val START_URL = "https://$HOST/assets/www/index.html"
    }

    private lateinit var web: WebView
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var pendingTrip: Trip? = null
    private var geoCallback: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            geoCallback?.invoke(); geoCallback = null
            pendingTrip?.let { t -> pendingTrip = null; if (hasLocation()) launchTrip(t) else js("window.onNativeTrip && onNativeTrip(false)") }
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        web = findViewById(R.id.web)

        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setGeolocationEnabled(true)
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = true
        }
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == HOST) return false
                openExternal(u.toString())
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                if (hasLocation()) callback.invoke(origin, true, false)
                else {
                    geoCallback = { callback.invoke(origin, hasLocation(), false) }
                    permissionLauncher.launch(permissions())
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.nativeBack ? nativeBack() : false") { handled ->
                    if (handled != "true") { if (web.canGoBack()) web.goBack() else finish() }
                }
            }
        })
        if (savedInstanceState == null) web.loadUrl(START_URL) else web.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        js("window.onNativeResume && onNativeResume()")
    }

    private fun js(code: String) = runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(code, null) }

    private fun openExternal(url: String) = runOnUiThread {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    // ---------------- Permissions ----------------

    private fun permissions(): Array<String> {
        val p = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        return p.toTypedArray()
    }

    private fun hasLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasNotifications() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    // ---------------- Trips ----------------

    private fun requestTrip(t: Trip) {
        if (!hasLocation() || !hasNotifications()) { pendingTrip = t; permissionLauncher.launch(permissions()); return }
        launchTrip(t)
    }

    private fun launchTrip(t: Trip) {
        TrackingService.start(this, t)
        js("window.onNativeTrip && onNativeTrip(true)")
        if (Build.VERSION.SDK_INT >= 34 && !(getSystemService(NOTIFICATION_SERVICE) as NotificationManager).canUseFullScreenIntent()) {
            AlertDialog.Builder(this)
                .setMessage("So the alarm can appear over your lock screen, please allow \"full screen notifications\" for this app.")
                .setPositiveButton("Open settings") { _, _ ->
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))) }
                }
                .setNegativeButton("Not now", null).show()
            return
        }
        maybeAskBatteryExemption()
    }

    /** Samsung, Xiaomi, Oppo… stop background apps; ask once to be left alone. */
    private fun maybeAskBatteryExemption() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName) || prefs.getBoolean("asked_battery", false)) return
        prefs.edit().putBoolean("asked_battery", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Keep the alarm reliable")
            .setMessage("Some phones stop apps in the background to save battery, which could stop your alarm. On the next screen open Battery and choose \"Unrestricted\" (Samsung) or \"Don't optimise\".")
            .setPositiveButton("Open settings") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    // ---------------- Google sign-in ----------------

    private fun googleSignIn() {
        val clientId = getString(R.string.google_web_client_id)
        if (clientId.isBlank()) { js("window.onNativeSignIn && onNativeSignIn(null, 'not-configured')"); return }
        lifecycleScope.launch {
            try {
                val req = GetCredentialRequest.Builder()
                    .addCredentialOption(GetSignInWithGoogleOption.Builder(clientId).build())
                    .build()
                val res = CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, req)
                val c = res.credential
                if (c is CustomCredential && c.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val token = GoogleIdTokenCredential.createFrom(c.data).idToken
                    js("window.onNativeSignIn && onNativeSignIn(${JSONObject.quote(token)}, null)")
                } else js("window.onNativeSignIn && onNativeSignIn(null, 'unexpected-credential')")
            } catch (e: Exception) {
                js("window.onNativeSignIn && onNativeSignIn(null, ${JSONObject.quote(e.javaClass.simpleName + ": " + (e.message ?: ""))})")
            }
        }
    }

    // ---------------- Bridge for the web app ----------------

    inner class Bridge {
        @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME
        @JavascriptInterface fun isRunning(): Boolean = TrackingService.running
        @JavascriptInterface fun isRinging(): Boolean = TrackingService.ringing
        @JavascriptInterface fun activeTrip(): String = if (TrackingService.running) ActiveTrip.load(this@MainActivity)?.toJson() ?: "" else ""
        @JavascriptInterface fun startTrip(json: String) {
            val t = runCatching { Trip.fromJson(json) }.getOrNull() ?: return
            runOnUiThread { requestTrip(t) }
        }
        @JavascriptInterface fun stopTrip() = TrackingService.stop(this@MainActivity)
        @JavascriptInterface fun openExternal(url: String) {
            if (url.startsWith("https://") || url.startsWith("sms:") || url.startsWith("smsto:")) this@MainActivity.openExternal(url)
        }
        @JavascriptInterface fun share(text: String, url: String) = runOnUiThread {
            val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "$text\n$url")
            runCatching { startActivity(Intent.createChooser(i, null)) }
        }
        @JavascriptInterface fun signIn() = runOnUiThread { googleSignIn() }
    }
}
