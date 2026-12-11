package dev.nexbots.android

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.PackageInfo
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.core.content.FileProvider
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.widget.LinearLayout
import android.widget.ImageView
import androidx.activity.result.PickVisualMediaRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.biometric.BiometricPrompt
import androidx.biometric.BiometricManager
import android.app.KeyguardManager
import android.media.RingtoneManager
import android.widget.Button
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** Native NEXBOTS companion: dynamic website + Android capabilities.
 * Only HTTPS nexbots.pages.dev can call the native bridge. Never load unknown
 * origins in our WebView, never expose account tokens to external applications.
 */
class MainActivity : FragmentActivity() {
    private val base = "https://nexbots.pages.dev"
    private val domain = "nexbots.pages.dev"
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private var currentNotice: TextView? = null
    private var offlineMode = false
    private var renderedWebsite = false
    private var routeProxy: NexbotsRouteProxy? = null
    private var relayRetried = false
    private var failedNavigation = false
    private var lastReconnectAt = 0L
    private var lastPagePath = "/private"
    @Volatile private var forceBundledShell = false
    private var splash: LinearLayout? = null
    private val devicePrefs by lazy { getSharedPreferences("nexbots_device", MODE_PRIVATE) }
    private var lockOverlay: LinearLayout? = null
    private var authenticating = false
    private var chosenSoundKind = "message"
    private var credentialCallback: ((Boolean)->Unit)? = null
    private val credentialLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val cb=credentialCallback;credentialCallback=null;authenticating=false;cb?.invoke(result.resultCode==RESULT_OK)
    }
    private val soundPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if(result.resultCode==RESULT_OK){
            @Suppress("DEPRECATION")
            val uri=result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            devicePrefs.edit().putString(chosenSoundKind+"_sound",uri?.toString()?:"").apply()
        }
        devicePreferences()
    }
    private fun devicePreferences(error:String=""){
        val result=JSONObject().put("lock",devicePrefs.getBoolean("lock",false)).put("error",error)
        for(kind in listOf("message","call")){
            val key=kind+"_sound";val raw=devicePrefs.getString(key,null)
            val title=if(raw==null) "صوت النظام" else if(raw.isBlank()) "صامت" else try{RingtoneManager.getRingtone(this,Uri.parse(raw))?.getTitle(this)?:"نغمة مخصصة"}catch(_:Exception){"نغمة مخصصة"}
            result.put(kind+"Title",title)
        }
        emit("nx-device-preferences",result)
    }
    private fun pickDeviceSound(kind:String){
        if(kind !in listOf("message","call"))return
        chosenSoundKind=kind
        val type=if(kind=="call")RingtoneManager.TYPE_RINGTONE else RingtoneManager.TYPE_NOTIFICATION
        val raw=devicePrefs.getString(kind+"_sound",null)
        val current=if(raw==null)RingtoneManager.getDefaultUri(type) else if(raw.isBlank())null else Uri.parse(raw)
        try{soundPicker.launch(Intent(RingtoneManager.ACTION_RINGTONE_PICKER).putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE,type).putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT,true).putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT,true).putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,current))}
        catch(_:Exception){devicePreferences("لا تتوفر مكتبة النغمات على هذا الجهاز")}
    }
    private fun verifyDevice(done:(Boolean)->Unit){
        if(authenticating)return
        val km=getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if(!km.isDeviceSecure){done(false);return}
        authenticating=true
        if(Build.VERSION.SDK_INT>=30){
            val prompt=BiometricPrompt(this,ContextCompat.getMainExecutor(this),object:BiometricPrompt.AuthenticationCallback(){
                override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult){authenticating=false;done(true)}
                override fun onAuthenticationError(code:Int,message:CharSequence){authenticating=false;done(false)}
            })
            try{prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("NEXBOTS").setSubtitle("تأكيد هويتك").setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL).build())}
            catch(_:Exception){authenticating=false;done(false)}
        }else{
            @Suppress("DEPRECATION")
            val intent=km.createConfirmDeviceCredentialIntent("NEXBOTS","تأكيد هويتك")
            if(intent==null){authenticating=false;done(false);return}
            credentialCallback=done
            try{credentialLauncher.launch(intent)}catch(_:Exception){credentialCallback=null;authenticating=false;done(false)}
        }
    }
    private fun setDeviceLock(enabled:Boolean){
        verifyDevice{ok->if(ok){devicePrefs.edit().putBoolean("lock",enabled).apply();devicePreferences()}else devicePreferences("لم يكتمل التحقق من الهوية. تأكد من ضبط قفل الهاتف.")}
    }
    private fun coverLocked(){
        if(!::root.isInitialized||!devicePrefs.getBoolean("lock",false)||lockOverlay!=null)return
        val panel=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;setBackgroundColor(Color.rgb(9,10,9));isClickable=true;isFocusable=true}
        panel.addView(ImageView(this).apply{setImageResource(R.mipmap.ic_launcher)},LinearLayout.LayoutParams(dp(96),dp(96)))
        panel.addView(TextView(this).apply{text="NEXBOTS";textSize=29f;gravity=Gravity.CENTER;setTextColor(Color.rgb(220,185,111));setPadding(0,dp(18),0,dp(18))})
        panel.addView(Button(this).apply{text="فتح التطبيق";setOnClickListener{unlockDevice()}})
        root.addView(panel,FrameLayout.LayoutParams(-1,-1));lockOverlay=panel
        web.importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }
    private fun unlockDevice(){
        if(lockOverlay==null)return
        verifyDevice{ok->if(ok){lockOverlay?.let{root.removeView(it)};lockOverlay=null;web.importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO;window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)}}
    }
    override fun onStop(){
        super.onStop()
        if(!authenticating)coverLocked()
    }
    private val photoPicker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val cb = uploadResult; uploadResult = null
        if (uri != null) { try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {} }
        cb?.onReceiveValue(uri?.let { arrayOf(it) })
    }
    private val multiPhotoPicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        val cb = uploadResult; uploadResult = null
        uris.forEach { try { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {} }
        cb?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }
    private var pendingCallAction: JSONObject? = null
    private val connectivity by lazy { getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            runOnUiThread {
                if (::web.isInitialized && !isNetworkAvailable()) {
                    // Keep the last actual screen in memory; no offline page replacement.
                    web.settings.cacheMode = WebSettings.LOAD_DEFAULT
                }
            }
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                runOnUiThread {
                    if (::web.isInitialized) web.settings.cacheMode = WebSettings.LOAD_DEFAULT
                    // Keep the loaded shell coherent on reconnect; JS handles synchronization.
                    if (::web.isInitialized && (offlineMode || forceBundledShell) && isNetworkAvailable()) reconnectWebsite()
                }
            }
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val downloads = linkedMapOf<String, Long>()
    private data class AppUpdate(
        val requestId: String, val id: Long, val versionCode: Long,
        val sha256: String, val expectedSize: Long, val fileName: String
    )
    private val appUpdates = linkedMapOf<Long, AppUpdate>()
    private var pendingApkInstall: File? = null
    private val unknownSources = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val candidate = pendingApkInstall
        pendingApkInstall = null
        if (candidate != null && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) {
            launchApkInstaller(candidate)
        } else if (candidate != null) {
            showTopMessage("يحتاج تثبيت التحديث إلى موافقتك من إعدادات Android")
        }
    }
    private var uploadResult: ValueCallback<Array<Uri>>? = null
    private val chooseFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = uploadResult
        uploadResult = null
        val uris = if (result.resultCode == RESULT_OK)
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            else null
        if (uris.isNullOrEmpty()) {
            callback?.onReceiveValue(null)
        } else {
            // Persist the SAF read grant before returning the content:// reference
            // to Chromium, which may read it much later during story-video upload.
            // Some third-party providers only offer temporary grants.
            uris.forEach { uri ->
                if (uri.scheme == "content") {
                    try {
                        contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: SecurityException) {
                        // A temporary grant is still valid for immediate use.
                    } catch (_: IllegalArgumentException) {
                        // Provider did not offer a persistable document grant.
                    }
                }
            }
            callback?.onReceiveValue(uris)
        }
    }
    // WebRTC microphone access is restricted to the official HTTPS origin.
    // Keep one outstanding Chromium request; never grant camera or other resources.
    private var pendingMicrophone: PermissionRequest? = null
    private var microphonePromptActive = false
    private fun trustedMicrophoneOrigin(uri: Uri?): Boolean =
        uri != null && uri.scheme == "https" && uri.host == domain &&
            (uri.port == -1 || uri.port == 443) && uri.userInfo == null

    private fun canGrantMicrophone(request: PermissionRequest): Boolean =
        !isFinishing && !isDestroyed && ::web.isInitialized &&
            trustedMicrophoneOrigin(request.origin) &&
            trustedMicrophoneOrigin(web.url?.let { Uri.parse(it) }) &&
            request.resources.contentEquals(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))

    private fun cancelPendingMicrophone() {
        val request = pendingMicrophone
        pendingMicrophone = null
        request?.deny()
    }

    private val requestMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        microphonePromptActive = false
        val request = pendingMicrophone
        pendingMicrophone = null
        if (request != null) {
            if (granted && canGrantMicrophone(request) &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else {
                request.deny()
                if (!granted) showTopMessage("اسمح بالميكروفون من إعدادات التطبيق ثم أعد محاولة المكالمة.")
            }
        }
    }

    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(this, "يمكن تفعيل الإشعارات من إعدادات التطبيق لاحقاً", Toast.LENGTH_LONG).show()
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            appUpdates[id]?.let { pollAppUpdate(it); return }
            val requestId = downloads.entries.find { it.value == id }?.key ?: return
            // ACTION_DOWNLOAD_COMPLETE also fires for FAILED downloads; do not
            // claim success without checking DownloadManager's actual status.
            pollDownload(requestId, id)
        }
    }
    private val deviceId by lazy {
        val prefs = getSharedPreferences("nexbots_android", MODE_PRIVATE)
        prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("device_id", it).apply() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createNotificationChannels()
        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(9,10,9)) }
        web = WebView(this).apply { setBackgroundColor(Color.rgb(9,10,9)); overScrollMode = android.view.View.OVER_SCROLL_NEVER }
        web.settings.apply {
            javaScriptEnabled = true
            userAgentString = userAgentString + " NEXBOTSNative/" + installedVersionCode()
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false // Packaged assets are streamed via the HTTPS-origin interceptor.
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
        }
        WebView.setWebContentsDebuggingEnabled(false)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(web, "NexbotsAndroid", setOf(base)) { _, msg, origin, mainFrame, _ ->
                if (!mainFrame || origin.toString() != base) return@addWebMessageListener
                val payload = try { JSONObject(msg.data ?: "") } catch (_: Exception) { return@addWebMessageListener }
                runOnUiThread {
                    when (payload.optString("action")) {
                        "getDevicePreferences" -> devicePreferences()
                        "pickDeviceSound" -> pickDeviceSound(payload.optString("kind"))
                        "setDeviceLock" -> setDeviceLock(payload.optBoolean("enabled"))
                        "googleSignIn" -> payload.optString("requestId").take(96).takeIf { it.isNotEmpty() }?.let { googleSignIn(it) }
                        "openExternal" -> openExternal(payload.optString("url"))
                        "shareLink" -> shareNativeLink(payload)
                        "downloadProject" -> startDownload(payload)
                        "openDownload" -> openDownload(payload.optString("requestId"))
                        "getAppVersion" -> replyAppVersion(payload)
                        "installAppUpdate" -> { appUpdateEvent(payload.optString("requestId").take(96), "error", error = "نزّل التحديث من صفحة NEXBOTS الرسمية أو Google Play"); openExternal(base + "/download") }
                        "requestPushToken" -> sendPushToken()
                        "setPushAccount" -> setPushAccount(payload.optString("uid"))
                        "requestCallAction" -> sendPendingCallAction(payload.optString("uid"))
                    }
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.method != "GET" || request.url.scheme != "https" || request.url.host != domain || request.url.port !in listOf(-1,443)) return null
                val path = request.url.encodedPath ?: "/"
                if (path.contains("..") || path.contains("%") || path.startsWith("/api/")) return null
                val bundled = if (request.isForMainFrame && (forceBundledShell || !isNetworkAvailable())) "index.html" else if (path.startsWith("/assets/") || path in bundledStatic) path.removePrefix("/") else return null
                if (!request.isForMainFrame && !forceBundledShell && isNetworkAvailable()) return null
                return packagedResponse(bundled)
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.scheme == "https" && uri.host == domain && !((uri.path ?: "").let { it == "/download" || it.startsWith("/download/") })) return false
                if (request.isForMainFrame) openExternal(uri.toString())
                return true
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                rememberPath(url)
            }
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                cancelPendingMicrophone()
                failedNavigation = false
                super.onPageStarted(view, url, favicon)
            }
            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (Uri.parse(url).host == domain && !failedNavigation) {
                    offlineMode = forceBundledShell || !isNetworkAvailable()
                    renderedWebsite = true
                    rememberPath(url)
                    sendPushToken()
                }
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && request.url.host == domain) {
                    failedNavigation = true
                    if (forceBundledShell) return
                    if (error.errorCode != ERROR_FAILED_SSL_HANDSHAKE && !relayRetried &&
                        routeProxy?.relayAvailable == true && isNetworkAvailable()) {
                        relayRetried = true
                        routeProxy?.preferRelay = true
                        view.post { if (!isFinishing && !isDestroyed) view.loadUrl(base + safePath(lastPagePath)) }
                        return
                    }
                    // Never bypass certificate errors. Use only the packaged, same-origin UI.
                    forceBundledShell = true
                    offlineMode = true
                    lastReconnectAt = android.os.SystemClock.elapsedRealtime()
                    showTopMessage(if (error.errorCode == ERROR_FAILED_SSL_HANDSHAKE)
                        "تعذّر تأمين الاتصال بالخادم." else "تعذّر الاتصال مؤقتًا. سنعيد المحاولة عند فتح التطبيق.")
                    view.post { if (!isFinishing && !isDestroyed) view.loadUrl(base + safePath(lastPagePath)) }
                }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!canGrantMicrophone(request) || pendingMicrophone != null || microphonePromptActive) {
                    request.deny()
                    return
                }
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    return
                }
                pendingMicrophone = request
                microphonePromptActive = true
                try {
                    requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                } catch (_: Exception) {
                    microphonePromptActive = false
                    cancelPendingMicrophone()
                }
            }
            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingMicrophone === request) pendingMicrophone = null
            }
            override fun onShowFileChooser(view: WebView?, callback: ValueCallback<Array<Uri>>?, params: FileChooserParams?): Boolean {
                if (params == null || callback == null) return false
                uploadResult?.onReceiveValue(null)
                uploadResult = callback
                val accept = params.acceptTypes.flatMap { it.split(',') }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                val onlyMedia = accept.isNotEmpty() && accept.all { it.startsWith("image/") || it.startsWith("video/") || it in listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".mp4", ".mov", ".webm") }
                if (onlyMedia) {
                    val hasImage = accept.any { it.startsWith("image/") || it in listOf(".jpg", ".jpeg", ".png", ".webp", ".gif") }
                    val hasVideo = accept.any { it.startsWith("video/") || it in listOf(".mp4", ".mov", ".webm") }
                    val kind = if (hasImage && hasVideo) ActivityResultContracts.PickVisualMedia.ImageAndVideo else if (hasVideo) ActivityResultContracts.PickVisualMedia.VideoOnly else ActivityResultContracts.PickVisualMedia.ImageOnly
                    try {
                        if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) multiPhotoPicker.launch(PickVisualMediaRequest(kind)) else photoPicker.launch(PickVisualMediaRequest(kind))
                        return true
                    } catch (_: Exception) { /* Old devices may fall back to their system document picker. */ }
                }
                // ACTION_OPEN_DOCUMENT returns durable SAF content:// grants,
                // unlike ACTION_GET_CONTENT used by some default WebView choosers.
                // Preserve MIME filters and multiple-selection support.
                val picker = if (params.mode == FileChooserParams.MODE_OPEN ||
                    params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    // WebView can return one comma-separated accept entry
                    // (e.g. "video/mp4,.mp4" or "image/png,image/jpeg").
                    // Passing that entire string as Intent.type is invalid.
                    val types = params.acceptTypes
                        .flatMap { it.split(',') }.map { it.trim() }
                        .filter { it.matches(Regex("^[a-zA-Z0-9*+._-]+/[a-zA-Z0-9*+._-]+$")) }
                        .distinct()
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                        type = if (types.size == 1) types.first() else "*/*"
                        if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                            params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                    }
                } else params.createIntent()
                return try {
                    chooseFile.launch(picker)
                    true
                } catch (_: ActivityNotFoundException) {
                    // Fallback for devices lacking a DocumentsUI provider.
                    try { chooseFile.launch(params.createIntent()); true }
                    catch (_: Exception) {
                        uploadResult?.onReceiveValue(null); uploadResult = null; true
                    }
                } catch (_: Exception) {
                    uploadResult?.onReceiveValue(null); uploadResult = null; true
                }
            }
            override fun onCreateWindow(view: WebView?, dialog: Boolean, gesture: Boolean, result: android.os.Message?): Boolean {
                if (!gesture || result == null) return false
                val popup = WebView(this@MainActivity)
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        openExternal(request.url.toString())
                        popup.post { popup.destroy() }
                        return true
                    }
                }
                (result.obj as WebView.WebViewTransport).webView = popup
                result.sendToTarget()
                return true
            }
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        showWelcome()
        coverLocked()
        captureNotificationCallAction(intent)
        lastPagePath = pathFromIntent(intent) ?: "/private"
        forceBundledShell = !isNetworkAvailable()
        offlineMode = forceBundledShell
        web.settings.cacheMode = if (forceBundledShell) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_NO_CACHE
        // Online launches fetch the current website; packaged shell is offline fallback only.
        configureRouteProxy { if (!isFinishing && !isDestroyed) web.loadUrl(base + lastPagePath) }
        try { connectivity.registerDefaultNetworkCallback(networkCallback) } catch (_: Exception) { /* WebView error handling is the fallback. */ }
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            handler.postDelayed({ if (!isFinishing && !isDestroyed) requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }, 3400)
        }
        FirebaseMessaging.getInstance().subscribeToTopic("nexbots_announcements")
    }

    // Accept links from the verified NEXBOTS origin only.
    private fun safePath(path: String?): String {
        if (path.isNullOrBlank() || path.length > 320 || path.contains("//") || path.contains("..")) return "/"
        val fixed = setOf("/", "/explore", "/plans", "/support", "/verification",
            "/account", "/chat", "/private", "/admin", "/games", "/calls", "/channels", "/settings", "/help", "/report-problem")
        if (path in fixed) return path
        if (Regex("/u/[A-Za-z0-9_-]{1,128}").matches(path) ||
            Regex("/private/t/[A-Za-z0-9_-]{1,80}").matches(path) ||
            Regex("/(?:c|g)/[a-f0-9]{12}").matches(path)) return path
        return "/"
    }

    private fun pathFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        if (intent.action == Intent.ACTION_VIEW) {
            val url = intent.data ?: return null
            if (url.scheme != "https" || url.host != domain || url.port !in listOf(-1,443)) return null
            val path = safePath(url.encodedPath ?: "/")
            if(path=="/private"){
                val to=url.getQueryParameter("to")?.takeIf{Regex("[A-Za-z0-9_-]{1,128}").matches(it)}
                if(to!=null)return "/private?to="+to
            }
            if(path=="/games"){
                val invite=url.getQueryParameter("invite")?.takeIf{Regex("[0-9a-fA-F-]{36}").matches(it)}
                if(invite!=null)return "/games?invite="+invite
                val arcade=url.getQueryParameter("arcadeInvite")?.takeIf{Regex("[0-9a-fA-F-]{36}").matches(it)}
                val game=url.getQueryParameter("arcadeGame")?.takeIf{it in listOf("soccer","fighter","shooter","racer")}
                if(arcade!=null&&game!=null)return "/games?arcadeGame="+game+"&arcadeInvite="+arcade
            }
            return path
        }
        return intent.getStringExtra("path")?.let(::safePath)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val callAction = captureNotificationCallAction(intent)
        if (callAction && !offlineMode && trustedMicrophoneOrigin(web.url?.let { Uri.parse(it) })) {
            emit("nexbots-native-resumed", JSONObject())
            return
        }
        pathFromIntent(intent)?.let {
            lastPagePath = it
            getSharedPreferences("nexbots_android", MODE_PRIVATE).edit()
                .putString("last_page_path", it).apply()
            web.settings.cacheMode = if (isNetworkAvailable()) WebSettings.LOAD_DEFAULT
                                     else WebSettings.LOAD_CACHE_ELSE_NETWORK
            web.loadUrl(base + it)
        }
    }

    private fun rememberPath(url: String?) {
        val uri = try { Uri.parse(url) } catch (_: Exception) { return }
        if (uri?.scheme == "https" && uri.host == domain) {
            // Persist just an internal route, not private HTML or credentials.
            val route = uri.encodedPath ?: "/"
            val safe = safePath(route)
            if (safe == route) {
                lastPagePath = safe
                getSharedPreferences("nexbots_android", MODE_PRIVATE).edit()
                    .putString("last_page_path", safe).apply()
            }
        }
    }

    // The proxy affects only the canonical NEXBOTS HTTPS host, not other apps or Google.
    private fun configureRouteProxy(start: () -> Unit) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE_REVERSE_BYPASS)) {
            start(); return
        }
        try {
            val local = NexbotsRouteProxy(domain, getString(R.string.nx_relay_host))
            routeProxy = local
            val config = ProxyConfig.Builder().addProxyRule("http://127.0.0.1:" + local.port)
                .addBypassRule("https://" + domain + ":443").setReverseBypassEnabled(true).build()
            ProxyController.getInstance().setProxyOverride(config, ContextCompat.getMainExecutor(this)) { start() }
        } catch (_: Exception) {
            routeProxy?.close()
            routeProxy = null
            start()
        }
    }

    private fun reconnectWebsite() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastReconnectAt != 0L && now - lastReconnectAt < 10000L) return
        lastReconnectAt = now
        relayRetried = false
        routeProxy?.preferRelay = false
        forceBundledShell = false
        offlineMode = false
        web.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        web.loadUrl(base + safePath(lastPagePath))
    }

    private fun isNetworkAvailable(): Boolean {
        val net = connectivity.activeNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(net) ?: return false
        // INTERNET alone also exists on captive / disconnected networks.
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private val bundledStatic = setOf("/nexbots-flat.svg","/nexbots-logo.png","/nexbots-logo.webp","/gold-wordmark.svg","/gold-chat-ribbons.svg","/gold-voice-stage.svg","/gold-voice-wordmark.svg","/gold-arena-controller.svg","/gold-arena-categories.svg","/gold-profile-cover.svg","/arena-covers.webp","/manifest.webmanifest","/offline.html")
    private fun packagedResponse(path: String): WebResourceResponse? {
        if (!path.matches(Regex("[A-Za-z0-9_./-]{1,240}")) || path.contains("..")) return null
        val mime = when (path.substringAfterLast('.')) { "html" -> "text/html"; "js","mjs" -> "application/javascript"; "css" -> "text/css"; "svg" -> "image/svg+xml"; "png" -> "image/png"; "webp" -> "image/webp"; "woff2" -> "font/woff2"; "woff" -> "font/woff"; "json","webmanifest" -> "application/json"; else -> "application/octet-stream" }
        return try { WebResourceResponse(mime, if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("svg")) "UTF-8" else null, 200, "OK", mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"), assets.open("site-shell/" + path)) } catch (_: Exception) { null }
    }
    private fun showWelcome() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.rgb(9,10,9)) }
        val image = ImageView(this).apply { setImageResource(R.mipmap.ic_launcher); contentDescription = "NEXBOTS" }
        panel.addView(image, LinearLayout.LayoutParams(dp(104),dp(104)))
        val title = TextView(this).apply { text = "NEXBOTS"; textSize = 30f; letterSpacing = .12f; gravity = Gravity.CENTER; setTextColor(Color.rgb(225,190,119)); setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD); setPadding(0,dp(20),0,0) }
        panel.addView(title)
        panel.addView(TextView(this).apply { text = "THE NEXT GENERATION"; textSize = 11f; letterSpacing = .2f; setTextColor(Color.rgb(177,166,143)); gravity = Gravity.CENTER; setPadding(0,dp(8),0,0) })
        root.addView(panel, FrameLayout.LayoutParams(-1,-1)); splash = panel; panel.bringToFront()
        handler.postDelayed({ if(splash === panel) { root.removeView(panel); splash = null } },3000)
    }
    private fun showOffline() {
        if (!::web.isInitialized || isFinishing) return
        offlineMode = true
        val requested = if (lastPagePath in setOf("/", "/explore", "/chat", "/private", "/account")) lastPagePath else "/"
        forceBundledShell = true
        web.loadUrl(base + if (requested == "/") "/private" else requested)
    }

    private fun showTopMessage(message: String) {
        if (!::root.isInitialized || isFinishing) return
        currentNotice?.let { root.removeView(it) }
        val banner = TextView(this).apply {
            text = message
            textDirection = TextView.TEXT_DIRECTION_RTL
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(19), dp(15), dp(19), dp(15))
            background = GradientDrawable().apply {
                setColor(Color.rgb(31, 29, 24))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.rgb(177, 145, 83))
            }
            elevation = dp(14).toFloat()
        }
        val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins(dp(14), 0, dp(14), dp(88))
        }
        root.addView(banner, params)
        currentNotice = banner
        handler.postDelayed({ if (::root.isInitialized && currentNotice === banner) {
            root.removeView(banner)
            currentNotice = null
        } }, 2800)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun emit(name: String, data: JSONObject) {
        if (Uri.parse(web.url ?: "").host != domain) return
        val safeName = JSONObject.quote(name)
        val safeValue = JSONObject.quote(data.toString())
        web.evaluateJavascript("window.dispatchEvent(new CustomEvent($safeName,{detail:JSON.parse($safeValue)}));", null)
    }

    // MainActivity is exported for app links. A private random nonce issued by
    // our messaging service prevents external apps forging answer/decline intents.
    private fun captureNotificationCallAction(intent: Intent?): Boolean {
        val action = intent?.getStringExtra("nx_call_action") ?: return false
        if (action !in setOf("answer", "decline")) return false
        val callId = intent.getStringExtra("nx_call_id").orEmpty()
        val nonce = intent.getStringExtra("nx_call_nonce").orEmpty()
        val uid = intent.getStringExtra("nx_call_uid").orEmpty()
        val expires = intent.getLongExtra("nx_call_expires", 0L)
        if (!Regex("[0-9a-fA-F-]{36}").matches(callId) || nonce.isBlank() || expires <= System.currentTimeMillis()) return false
        val prefs = getSharedPreferences("nexbots_android", MODE_PRIVATE)
        if (uid.isBlank() || prefs.getString("push_uid", "") != uid ||
            prefs.getString("call_action_id", "") != callId || prefs.getString("call_action_nonce", "") != nonce ||
            prefs.getLong("call_action_expires", 0L) != expires) return false
        prefs.edit().remove("call_action_id").remove("call_action_nonce").remove("call_action_expires").apply()
        pendingCallAction = JSONObject().put("action", action).put("callId", callId).put("uid", uid).put("expiresAt", expires)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel("call:$callId", 1)
        intent.removeExtra("nx_call_action")
        intent.removeExtra("nx_call_nonce")
        return true
    }

    private fun sendPendingCallAction(uid: String) {
        val data = pendingCallAction ?: return
        if (data.optLong("expiresAt") <= System.currentTimeMillis()) { pendingCallAction = null; return }
        if (uid.isBlank() || data.optString("uid") != uid ||
            getSharedPreferences("nexbots_android", MODE_PRIVATE).getString("push_uid", "") != uid ||
            !trustedMicrophoneOrigin(web.url?.let { Uri.parse(it) })) return
        pendingCallAction = null
        emit("nexbots-native-call-action", data)
    }

    private fun setPushAccount(uid: String) {
        val safe = if (Regex("[A-Za-z0-9_-]{1,128}").matches(uid)) uid else ""
        val prefs = getSharedPreferences("nexbots_android", MODE_PRIVATE)
        if (prefs.getString("push_uid", "") != safe) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
            pendingCallAction = null
            prefs.edit().remove("call_action_id").remove("call_action_nonce").remove("call_action_expires").apply()
        }
        prefs.edit().putString("push_uid", safe).apply()
    }

    private fun sendPushToken() {
        FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
            emit("nexbots-native-push-token", JSONObject().put("token", token).put("deviceId", deviceId).put("delivery", "native-v3"))
        }
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    private fun replyAppVersion(payload: JSONObject) {
        val id = payload.optString("requestId").take(96)
        if (id.isBlank()) return
        @Suppress("DEPRECATION")
        val installed = packageManager.getPackageInfo(packageName, 0)
        emit("nexbots-native-app-version", JSONObject()
            .put("requestId", id)
            .put("versionCode", installedVersionCode())
            .put("versionName", installed.versionName ?: ""))
    }

    private fun appUpdateEvent(id: String, state: String, progress: Int = 0, error: String = "") {
        val event = JSONObject().put("requestId", id).put("state", state).put("progress", progress)
        if (error.isNotEmpty()) event.put("error", error)
        emit("nexbots-native-app-update", event)
    }

    // Download into this application's own storage; never ask users to open the
    // Files app. Android Package Installer still requires the user's approval.
    private fun startAppUpdate(payload: JSONObject) {
        val requestId = payload.optString("requestId").take(96)
        val url = payload.optString("url")
        val version = payload.optLong("versionCode", -1L)
        val length = payload.optLong("size", -1L)
        val hash = payload.optString("sha256").lowercase()
        val uri = try { Uri.parse(url) } catch (_: Exception) { null }
        if (requestId.isBlank() || uri?.scheme != "https" || uri.host != domain ||
            uri.path != "/api/app-release/apk" || uri.query != null || uri.fragment != null ||
            version <= installedVersionCode() || version > Int.MAX_VALUE ||
            length < 102400L || length > 50L * 1024L * 1024L ||
            !Regex("[a-f0-9]{64}").matches(hash)) {
            appUpdateEvent(requestId, "error", error = "رابط التطبيق أو بيانات الإصدار غير صحيحة")
            return
        }
        if (!isNetworkAvailable()) {
            appUpdateEvent(requestId, "error", error = "اتصل بالإنترنت لتنزيل تحديث التطبيق")
            return
        }
        if (appUpdates.values.any { it.versionCode == version }) {
            appUpdateEvent(requestId, "error", error = "يجري تنزيل هذا التحديث بالفعل")
            return
        }
        val name = "NEXBOTS-update-${version}-${hash.take(8)}.apk"
        try {
            val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: throw IllegalStateException("App download directory unavailable")
            val file = File(dir, name)
            if (file.exists()) file.delete()
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(uri).apply {
                setTitle("تحديث تطبيق NEXBOTS")
                setDescription("حزمة Android الرسمية — سيتم فتح شاشة التثبيت")
                setMimeType("application/vnd.android.package-archive")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
                setDestinationInExternalFilesDir(this@MainActivity, Environment.DIRECTORY_DOWNLOADS, name)
            }
            val id = dm.enqueue(request)
            val update = AppUpdate(requestId, id, version, hash, length, name)
            appUpdates[id] = update
            pollAppUpdate(update)
        } catch (error: Exception) {
            appUpdateEvent(requestId, "error", error = "تعذّر بدء تنزيل APK على هذا الجهاز")
        }
    }

    private fun pollAppUpdate(update: AppUpdate) {
        if (!appUpdates.containsKey(update.id) || isFinishing) return
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        try {
            dm.query(DownloadManager.Query().setFilterById(update.id))?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    appUpdates.remove(update.id)
                    appUpdateEvent(update.requestId, "error", error = "اختفى ملف التنزيل من مدير التنزيلات")
                    return
                }
                val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val bytes = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val progress = if (total > 0L) ((bytes * 100L) / total).toInt().coerceIn(0, 100) else 0
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        appUpdates.remove(update.id)
                        verifyAndInstall(update)
                    }
                    DownloadManager.STATUS_FAILED -> {
                        appUpdates.remove(update.id)
                        appUpdateEvent(update.requestId, "error", error = "تعذّر تنزيل ملف التحديث، حاول مجددًا")
                    }
                    else -> {
                        appUpdateEvent(update.requestId, "progress", progress)
                        handler.postDelayed({ pollAppUpdate(update) }, 750)
                    }
                }
            }
        } catch (_: Exception) {
            appUpdates.remove(update.id)
            appUpdateEvent(update.requestId, "error", error = "تعذّر متابعة تنزيل التحديث")
        }
    }

    @Suppress("DEPRECATION")
    private fun validateApkPackage(file: File, expectedVersion: Long): String? {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                    else PackageManager.GET_SIGNATURES
        val archived = packageManager.getPackageArchiveInfo(file.absolutePath, flags)
            ?: return "لا يمكن قراءة حزمة Android بعد التنزيل"
        if (archived.packageName != packageName) return "ملف APK يخص تطبيقًا مختلفًا"
        val actualCode = if (Build.VERSION.SDK_INT >= 28) archived.longVersionCode
                         else archived.versionCode.toLong()
        if (actualCode != expectedVersion || actualCode <= installedVersionCode())
            return "رقم بناء APK لا يطابق الإصدار المنشور أو المثبّت"
        val installed = packageManager.getPackageInfo(packageName, flags)
        val candidateSignatures = if (Build.VERSION.SDK_INT >= 28) archived.signingInfo?.apkContentsSigners
                                  else archived.signatures
        val installedSignatures = if (Build.VERSION.SDK_INT >= 28) installed.signingInfo?.apkContentsSigners
                                  else installed.signatures
        if (candidateSignatures.isNullOrEmpty() || installedSignatures.isNullOrEmpty() ||
            candidateSignatures.size != installedSignatures.size ||
            !candidateSignatures.all { candidate ->
                installedSignatures.any { actual -> candidate.toByteArray().contentEquals(actual.toByteArray()) }
            }) return "توقيع APK مختلف عن توقيع التطبيق المثبّت؛ لا يمكن تثبيته كتحديث"
        return null
    }

    private fun verifyAndInstall(update: AppUpdate) {
        val file = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), update.fileName)
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                if (!file.exists() || file.length() != update.expectedSize)
                    return@withContext "ملف تحديث NEXBOTS غير مكتمل"
                val digest = MessageDigest.getInstance("SHA-256")
                FileInputStream(file).use { stream ->
                    val chunk = ByteArray(64 * 1024)
                    while (true) {
                        val n = stream.read(chunk)
                        if (n < 0) break
                        digest.update(chunk, 0, n)
                    }
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                if (sha != update.sha256) return@withContext "فشل التحقق من بصمة SHA-256 لملف التحديث"
                try { validateApkPackage(file, update.versionCode) }
                catch (_: Exception) { "تعذّر التأكد من هوية وتوقيع APK" }
            }
            if (message != null) {
                appUpdateEvent(update.requestId, "error", error = message)
                showTopMessage(message)
                file.delete()
                return@launch
            }
            appUpdateEvent(update.requestId, "ready", 100)
            launchApkInstaller(file)
        }
    }

    private fun launchApkInstaller(file: File) {
        try {
            if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                pendingApkInstall = file
                showTopMessage("اسمح لتطبيق NEXBOTS بتثبيت التحديث من الإعدادات")
                unknownSources.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:$packageName")))
                return
            }
            val contentUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (_: Exception) {
            showTopMessage("تعذّر فتح شاشة تثبيت التحديث. تحقق من صلاحيات التثبيت في Android.")
        }
    }

    private fun startDownload(payload: JSONObject) {
        val url = payload.optString("url")
        val requestId = payload.optString("requestId").take(96)
        val bearer = payload.optString("idToken")
        val filename = payload.optString("filename").substringAfterLast('/').replace(Regex("[^\\w.() -]"), "_").take(100).ifBlank { "nexbots-project.zip" }
        val uri = try { Uri.parse(url) } catch (_: Exception) { null }
        if (requestId.isEmpty() || uri?.scheme != "https" || uri.host != domain ||
            !Regex("/api/download/[A-Za-z0-9_-]{1,128}").matches(uri.path ?: "") || uri.query != null || bearer.length < 100) {
            emit("nexbots-native-download", JSONObject().put("requestId", requestId).put("state", "error").put("error", "طلب التنزيل غير صالح"))
            return
        }
        if (!isNetworkAvailable()) {
            showTopMessage("تعذّر بدء التنزيل. تحقق من الاتصال ثم أعد المحاولة.")
            emit("nexbots-native-download", JSONObject().put("requestId", requestId).put("state", "error").put("error", "لا يوجد اتصال بالإنترنت"))
            return
        }
        try {
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            val req = DownloadManager.Request(uri).apply {
                setTitle(filename)
                setDescription("تنزيل مشروع من NEXBOTS")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
                addRequestHeader("Authorization", "Bearer $bearer")
                setMimeType(fileMime(filename))
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, uniqueName(filename))
            }
            val downloadId = dm.enqueue(req)
            downloads[requestId] = downloadId
            pollDownload(requestId, downloadId)
        } catch (_: Exception) {
            showTopMessage("تعذّر بدء التنزيل، حاول مجددًا.")
            emit("nexbots-native-download", JSONObject().put("requestId", requestId).put("state", "error").put("error", "تعذر بدء التنزيل على الجهاز"))
        }
    }

    private fun pollDownload(requestId: String, downloadId: Long) {
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        try {
            dm.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                if (!cursor.moveToFirst()) return
                val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val bytes = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val progress = if (total > 0) ((bytes * 100L) / total).toInt().coerceIn(0, 100) else 0
                val state = when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> "done"
                    DownloadManager.STATUS_FAILED -> "error"
                    else -> "progress"
                }
                val event = JSONObject().put("requestId", requestId).put("state", state).put("progress", progress)
                if (state == "error") {
                    event.put("error", "فشل التنزيل؛ تحقق من اتصال الإنترنت أو صلاحية الملف")
                    showTopMessage("لم يكتمل التنزيل. حاول مجددًا.")
                }
                emit("nexbots-native-download", event)
                if (state == "progress" && !isFinishing) handler.postDelayed({ pollDownload(requestId, downloadId) }, 500)
                return
            }
        } catch (_: Exception) {
            emit("nexbots-native-download", JSONObject().put("requestId", requestId).put("state", "error").put("error", "تعذر متابعة التنزيل"))
        }
    }

    private fun openDownload(requestId: String) {
        // "فتح" means open the Downloads manager, not launch the ZIP or a random
        // editor. The user can see the actual saved file in Downloads.
        val id = downloads[requestId]
        if (id == null) {
            showTopMessage("لم يتم العثور على التنزيل في الجهاز.")
            return
        }
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val complete = try {
            dm.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                cursor.moveToFirst() && cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL
            } ?: false
        } catch (_: Exception) { false }
        if (!complete) {
            showTopMessage("الملف لم يكتمل تنزيله بعد.")
            return
        }
        try {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        } catch (_: ActivityNotFoundException) {
            // Some Android variants do not expose the Downloads UI.
            try {
                startActivity(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*"))
            } catch (_: Exception) {
                showTopMessage("تعذّر فتح التنزيلات. افتحها من مدير الملفات.")
            }
        } catch (_: Exception) {
            showTopMessage("تعذّر فتح التنزيلات. افتحها من مدير الملفات.")
        }
    }

    private fun uniqueName(filename: String): String {
        // Distinct name even if this project is downloaded more than once.
        val dot = filename.lastIndexOf('.')
        val head = if (dot > 0) filename.substring(0, dot) else filename
        val suffix = if (dot > 0) filename.substring(dot) else ""
        return "$head (${System.currentTimeMillis() % 1000000})$suffix"
    }

    private fun fileMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "zip" -> "application/zip"; "pdf" -> "application/pdf"
        "json" -> "application/json"; "js", "ts", "jsx", "tsx", "py", "php", "txt" -> "text/plain"
        else -> "application/octet-stream"
    }

    private fun shareNativeLink(payload: JSONObject) {
        val url = try { Uri.parse(payload.optString("url")) } catch (_: Exception) { return }
        if (url.scheme != "https" || url.host != domain || url.port != -1) return
        val path = url.encodedPath ?: return
        if (path != safePath(path) ||
            !path.startsWith("/u/")) return
        val title = payload.optString("title").take(90).ifBlank { "NEXBOTS" }
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, base + path)
                putExtra(Intent.EXTRA_SUBJECT, title)
            }
            startActivity(Intent.createChooser(send, "مشاركة عبر"))
        } catch (_: Exception) {
            showTopMessage("تعذّر فتح المشاركة على هذا الجهاز.")
        }
    }

    private fun openExternal(link: String) {
        try {
            val uri = Uri.parse(link)
            val scheme = uri.scheme?.lowercase() ?: return
            if (scheme !in setOf("https", "http", "mailto", "tel", "whatsapp", "tg")) return
            val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            if (scheme == "https" || scheme == "http") {
                // Resolve only browser activities, not an app claiming the target URL.
                intent.selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
            }
            startActivity(intent)
        } catch (_: Exception) {
            showTopMessage("تعذّر فتح الرابط. تحقق من توفر التطبيق المطلوب.")
        }
    }

    private fun googleSignIn(requestId: String) {
        if (!isNetworkAvailable()) {
            showTopMessage("تعذّر تسجيل الدخول. تحقق من الاتصال.")
            emit("nexbots-native-google-response", JSONObject().put("requestId", requestId).put("error", "لا يوجد اتصال بالإنترنت"))
            return
        }
        val clientId = getString(R.string.google_web_client_id)
        if (clientId.startsWith("PUT_")) {
            emit("nexbots-native-google-response", JSONObject().put("requestId", requestId).put("error", "يحتاج التطبيق إلى إعداد Google Client ID"))
            return
        }
        lifecycleScope.launch {
            try {
                val option = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
                val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
                val credential = CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, request).credential
                if (credential !is CustomCredential || credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    emit("nexbots-native-google-response", JSONObject().put("requestId", requestId).put("error", "لم يتم اختيار حساب Google صالح")); return@launch
                }
                val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
                emit("nexbots-native-google-response", JSONObject().put("requestId", requestId).put("idToken", token))
            } catch (error: GetCredentialException) {
                // The old generic error concealed OAuth/signing problems after account selection.
                // Log only the exception class/type, NEVER the Google ID token.
                android.util.Log.w("NEXBOTS.GoogleSignIn", "Credential Manager: ${error.javaClass.simpleName}; type=${error.type}")
                val message = when (error) {
                    is GetCredentialCancellationException ->
                        "توقفت عملية اختيار حساب Google. إذا اخترت حساباً ولم تلغِ العملية، تأكد من إضافة بصمة SHA-1 الخاصة بتوقيع APK في Firebase."
                    is GetCredentialProviderConfigurationException ->
                        "تعذّر تشغيل مزود تسجيل Google. حدّث خدمات Google Play، وتأكد من إعداد تطبيق Android في Firebase."
                    is NoCredentialException ->
                        "لم يتم العثور على حساب Google متاح. أضف حساباً للهاتف وحاول مجدداً."
                    else ->
                        "تعذّر تسجيل Google (${error.javaClass.simpleName}). تحقق من بصمة SHA-1 وGoogle OAuth في Firebase."
                }
                emit("nexbots-native-google-response", JSONObject().put("requestId", requestId).put("error", message))
            } catch (error: Exception) {
                android.util.Log.e("NEXBOTS.GoogleSignIn", "Google sign-in failed: ${error.javaClass.simpleName}")
                emit("nexbots-native-google-response", JSONObject().put("requestId", requestId).put("error", "تعذّر إتمام تسجيل Google. تأكد من إعدادات OAuth أو جرّب تحديث خدمات Google Play."))
            }
        }
    }

    private fun createNotificationChannels() {
        val service = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        service.createNotificationChannel(NotificationChannel("nexbots_messages", "الرسائل الخاصة", NotificationManager.IMPORTANCE_HIGH).apply { description = "إشعار عند وصول رسالة خاصة" })
        NexbotsMessagingService.ensureCallChannel(this)
        service.createNotificationChannel(NotificationChannel("nexbots_announcements", "إعلانات NEXBOTS", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "إشعارات إعلانات إدارة المنصة" })
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else super.onBackPressed() }
    override fun onResume() {
        super.onResume()
        if(lockOverlay!=null)handler.postDelayed({unlockDevice()},350)
        if (::web.isInitialized) {
            if (forceBundledShell && isNetworkAvailable()) reconnectWebsite()
            emit("nexbots-native-resumed", JSONObject())
            sendPushToken()
        }
    }
    override fun onDestroy() {
        cancelPendingMicrophone()
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        uploadResult?.onReceiveValue(null); uploadResult = null
        try { connectivity.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}
        web.stopLoading()
        if (routeProxy != null && WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            try { ProxyController.getInstance().clearProxyOverride(ContextCompat.getMainExecutor(this)) {} } catch (_: Exception) {}
        }
        routeProxy?.close()
        routeProxy = null
        web.loadUrl("about:blank")
        root.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}
