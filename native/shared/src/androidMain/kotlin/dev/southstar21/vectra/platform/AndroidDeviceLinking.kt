package dev.southstar21.vectra.platform

import com.google.mlkit.common.MlKitException
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.southstar21.vectra.core.platform.DeviceLinking
import dev.southstar21.vectra.core.platform.QrScan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import android.webkit.WebStorage
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File

/**
 * Android linking: the device name from system settings, the Google code scanner (it runs in Play
 * services and needs no camera permission), and [SignInWebActivity] for a Moodle university sign-in.
 */
class AndroidDeviceLinking(private val context: Context) : DeviceLinking {
    private var activity = WeakReference<Activity>(null)

    /** The scanner is shown over the foreground Activity. */
    fun attach(activity: Activity) {
        this.activity = WeakReference(activity)
    }

    override val deviceName: String
        get() = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.ifBlank { null }
            ?: listOf(Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, Build.MODEL).joinToString(" ")

    override val devicePlatform: String = "android"

    override suspend fun scanQr(): QrScan = withContext(Dispatchers.Main) {
        val host = activity.get() ?: return@withContext QrScan.Unavailable
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        suspendCancellableCoroutine<QrScan> { cont ->
            GmsBarcodeScanning.getClient(host, options).startScan()
                .addOnSuccessListener { code -> if (cont.isActive) cont.resume(code.rawValue?.let(QrScan::Code) ?: QrScan.Cancelled) }
                .addOnCanceledListener { if (cont.isActive) cont.resume(QrScan.Cancelled) }
                .addOnFailureListener { e -> if (cont.isActive) cont.resume(scanFailure(e)) }
        }
    }

    /** The scanner reports backing out of it (and a second scan while one is open) as failures. */
    private fun scanFailure(e: Exception): QrScan = when ((e as? MlKitException)?.errorCode) {
        MlKitException.CODE_SCANNER_CANCELLED, MlKitException.CODE_SCANNER_TASK_IN_PROGRESS -> QrScan.Cancelled
        MlKitException.CODE_SCANNER_CAMERA_PERMISSION_NOT_GRANTED -> QrScan.CameraDenied
        else -> QrScan.Unavailable
    }

    override suspend fun browserSignIn(url: String, callbackScheme: String): String? {
        // Whoever linked Moodle here before must not be signed in for this person.
        forgetBrowserSignIns()
        val result = CompletableDeferred<String?>()
        SignInWebActivity.pending = SignInWebActivity.Pending(callbackScheme, result)
        withContext(Dispatchers.Main) {
            val from = activity.get()
            val intent = Intent(from ?: context, SignInWebActivity::class.java).putExtra(SignInWebActivity.EXTRA_URL, url)
            if (from == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            (from ?: context).startActivity(intent)
        }
        return try {
            result.await()
        } finally {
            if (SignInWebActivity.pending?.result === result) SignInWebActivity.pending = null
        }
    }

    override suspend fun forgetBrowserSignIns() {
        // The folder exists once a WebView has run; without one there is nothing to load WebView for.
        if (!File(context.applicationInfo.dataDir, "app_webview").exists()) return
        withContext(Dispatchers.Main) {
            WebStorage.getInstance().deleteAllData()
            val cookies = CookieManager.getInstance()
            suspendCancellableCoroutine { cont -> cookies.removeAllCookies { if (cont.isActive) cont.resume(Unit) } }
            cookies.flush()
        }
    }
}

/**
 * A plain WebView for a university sign-in. It keeps the redirect to the app's callback scheme
 * for Vectra: a Custom Tab would hand `moodlemobile://` to the Moodle app when it is installed.
 */
class SignInWebActivity : ComponentActivity() {
    internal class Pending(val scheme: String, val result: CompletableDeferred<String?>)

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pending = pending
        val url = intent.getStringExtra(EXTRA_URL)
        if (pending == null || url == null) {
            finish()
            return
        }
        CookieManager.getInstance().setAcceptCookie(true)
        web = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val target = request.url.toString()
                    if (target.startsWith("${pending.scheme}:")) {
                        pending.result.complete(target)
                        finish()
                        return true
                    }
                    return false
                }
            }
        }
        setContentView(insideSystemBars(web))
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (web.canGoBack()) web.goBack() else finish()
                }
            },
        )
        if (savedInstanceState == null) web.loadUrl(url) else web.restoreState(savedInstanceState)
    }

    /** The app draws edge to edge, but a web page doesn't know about the bars or the keyboard. */
    private fun insideSystemBars(page: WebView): FrameLayout = FrameLayout(this).apply {
        setBackgroundColor(Color.WHITE)
        addView(page)
        WindowCompat.getInsetsController(window, this).run {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            val area = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(area.left, area.top, area.right, area.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::web.isInitialized) web.saveState(outState)
    }

    override fun onDestroy() {
        // Closing without reaching the callback is a cancel.
        if (isFinishing) pending?.result?.complete(null)
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "url"

        @Volatile
        internal var pending: Pending? = null
    }
}
