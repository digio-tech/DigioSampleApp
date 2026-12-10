package com.test.myapplication

import android.app.Activity
import android.Manifest

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge

import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.gms.auth.api.phone.SmsRetriever
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Collections


class TestWebviewActivity : ComponentActivity() {

    val YOUR_REDIRECTION_URL = "your-redirect-url.in"
    private lateinit var webView: WebView
    private var pendingPermissionRequest: PermissionRequest? = null
    var geoLocationPermissionCallback: GeolocationPermissions.Callback? = null
    var geoLocationOrigin: String? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var cameraImageUri: Uri? = null

    private var smsReceiverRegistered = false
    private var smsListenerActive = false

    private val allowedOriginRules = setOf(
        "https://*.digio.in",
        "https://*.digitallocker.gov.in",
        "https://*.npci.org.in",
        "https://*.egov-nsdl.com",
        "https://*.cdslindia.com",
        "https://*.vsign.in",
        "https://*.e-mudhra.com",
        "https://*.emudhra.com",
        "https://*.egov.proteantech.in",
    )

    private val otpReplyProxies: MutableSet<JavaScriptReplyProxy> =
        Collections.synchronizedSet(mutableSetOf())

    private val otpBridgeListener = WebViewCompat.WebMessageListener { _, message, _, _, replyProxy ->
        val data = message.data ?: return@WebMessageListener
        otpReplyProxies.add(replyProxy)
        when {
            data.startsWith("READY") -> startSmsUserConsent()
            data.startsWith("DETECTED") -> startSmsUserConsent()
            data.startsWith("LOG:") -> Log.d("SmsConsent", "[js] ${data.removePrefix("LOG:")}")
        }
    }

    private val smsConsentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != SmsRetriever.SMS_RETRIEVED_ACTION) return
            val extras = intent.extras ?: return
            val status = extras.get(SmsRetriever.EXTRA_STATUS) as? Status ?: return
            when (status.statusCode) {
                CommonStatusCodes.SUCCESS -> {
                    val consentIntent = IntentCompat.getParcelableExtra(
                        intent, SmsRetriever.EXTRA_CONSENT_INTENT, Intent::class.java
                    ) ?: return
                    try {
                        smsConsentLauncher.launch(consentIntent)
                    } catch (e: Exception) {
                        Log.e("SmsConsent", "launch failed", e)
                    }
                }
                CommonStatusCodes.TIMEOUT -> {
                    smsListenerActive = false
                    Log.d("SmsConsent", "timeout — re-arming")
                    startSmsUserConsent()
                }
            }
        }
    }

    private val smsConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        smsListenerActive = false
        if (result.resultCode == Activity.RESULT_OK) {
            val message = result.data?.getStringExtra(SmsRetriever.EXTRA_SMS_MESSAGE)
            if (message != null) {
                val otp = Regex("\\b(\\d{4,8})\\b").find(message)?.value
                Log.d("SmsConsent", "numeric OTP found in message")
                if (otp != null) broadcastOtpToFrames(otp)
                else Log.d("SmsConsent", "no numeric OTP found in message")
            }
        } else {
            Log.d("SmsConsent", "user denied consent")
        }
        startSmsUserConsent()
    }

    /** file chooser **/
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ){
            result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data: Intent? = result.data
            val results = when {
                data == null || data.data == null -> arrayOf(cameraImageUri)
                else -> WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
            }
            Log.e("CheckUri","path $results")
            fileChooserCallback?.onReceiveValue(results)
        }else {
            fileChooserCallback?.onReceiveValue(null)
        }
        fileChooserCallback = null

    }

    /**  Required permission handler **/
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        // Check if all permissions are granted
        val allPermissionsGranted = permissions.values.all { it }

        if (allPermissionsGranted) {
            pendingPermissionRequest?.grant(pendingPermissionRequest?.resources)
        } else {
            pendingPermissionRequest?.deny()
        }

        pendingPermissionRequest = null // Clear the pending request
    }

    /** geo permission handler **/
    private val geoPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ){ permission ->
        val allPermissionsGranted = permission.values.all { it }

        if (allPermissionsGranted) {
            geoLocationPermissionCallback?.invoke(geoLocationOrigin,true,false)
            geoLocationOrigin = null
        }else{
            geoLocationPermissionCallback?.invoke(geoLocationOrigin,false,false)
            geoLocationOrigin = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val doc_id = intent.getStringExtra("doc_id")
        val identifier = intent.getStringExtra("identifier")
        val token = intent.getStringExtra("token")
        val environment = intent.getStringExtra("environment")
        Log.e("Check_environment","$environment")
         val rootView = setupWebView(
            documentId = doc_id.toString(),
            identifier = identifier.toString(),
            tokenId = token.toString(),
            environment = environment.toString()
        )
        val container = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )}

        container.addView(
                rootView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )


        setContentView(container)

        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                systemBars.left,
                systemBars.top,
                systemBars.right,
                systemBars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(container)


        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }


    override fun onResume() {
        super.onResume()
        webView.onResume()
        registerSmsConsentReceiver()
    }

    override fun onPause() {
        webView.onPause()
        unregisterSmsConsentReceiver()
        super.onPause()
    }

    override fun onDestroy() {
        webView.apply {
            clearCache(true)
            clearHistory()
            stopLoading()
            destroy()
        }
        super.onDestroy()
    }

    private fun registerSmsConsentReceiver() {
        if (smsReceiverRegistered) return
        val filter = IntentFilter(SmsRetriever.SMS_RETRIEVED_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                smsConsentReceiver,
                filter,
                SmsRetriever.SEND_PERMISSION,
                null,
                Context.RECEIVER_EXPORTED
            )
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(smsConsentReceiver, filter, SmsRetriever.SEND_PERMISSION, null)
        }
        smsReceiverRegistered = true
    }

    private fun unregisterSmsConsentReceiver() {
        if (!smsReceiverRegistered) return
        try {
            unregisterReceiver(smsConsentReceiver)
        } catch (_: IllegalArgumentException) {
        }
        smsReceiverRegistered = false
    }

    private fun startSmsUserConsent() {
        if (smsListenerActive) return
        smsListenerActive = true
        SmsRetriever.getClient(this).startSmsUserConsent(null)
            .addOnSuccessListener { Log.d("SmsConsent", "listening for SMS (5 min window)") }
            .addOnFailureListener {
                smsListenerActive = false
                Log.e("SmsConsent", "startSmsUserConsent failed", it)
            }
    }

    private val otpBridgeScript = """
        (function() {
            if (window.__otpBridgeInstalled) return;
            window.__otpBridgeInstalled = true;

            var sel = 'input[autocomplete="one-time-code"], input[name*="otp" i], input[id*="otp" i], input[aria-label*="otp" i], input[placeholder*="otp" i], input[name*="code" i], input[id*="code" i], input[id^="otp_" i], input[name^="otp_" i]';

            function visible(el) {
                if (!el) return false;
                if (el.disabled || el.readOnly) return false;
                if (el.type === 'hidden') return false;
                var r = el.getBoundingClientRect();
                if (r.width === 0 || r.height === 0) return false;
                var cs = window.getComputedStyle(el);
                if (cs.display === 'none' || cs.visibility === 'hidden' || cs.opacity === '0') return false;
                return true;
            }

            function fillOtp(otp) {
                var inputs = Array.prototype.slice.call(document.querySelectorAll(sel)).filter(visible);
                if (inputs.length === 0) {
                    try { AndroidOtpBridge.postMessage('LOG:no visible inputs @ ' + location.origin); } catch(e){}
                    return;
                }
                var nativeInputSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                function setValue(el, val) {
                    try { nativeInputSetter.call(el, val); } catch (e) { el.value = val; }
                }
                function fire(el, ch) {
                    try { el.dispatchEvent(new KeyboardEvent('keydown', {key: ch, bubbles: true})); } catch(e) {}
                    try { el.dispatchEvent(new KeyboardEvent('keypress', {key: ch, bubbles: true})); } catch(e) {}
                    el.dispatchEvent(new Event('input', {bubbles: true}));
                    try { el.dispatchEvent(new KeyboardEvent('keyup', {key: ch, bubbles: true})); } catch(e) {}
                    el.dispatchEvent(new Event('change', {bubbles: true}));
                }
                var singleTarget = null;
                for (var i = 0; i < inputs.length; i++) {
                    var el = inputs[i];
                    if (el.maxLength <= 0 || el.maxLength >= otp.length) { singleTarget = el; break; }
                }
                if (singleTarget) {
                    try { AndroidOtpBridge.postMessage('LOG:fill single id=' + singleTarget.id + ' @ ' + location.origin); } catch(e){}
                    singleTarget.focus();
                    setValue(singleTarget, otp);
                    fire(singleTarget, otp.charAt(otp.length - 1));
                    singleTarget.blur();
                    return;
                }
                var n = Math.min(inputs.length, otp.length);
                try { AndroidOtpBridge.postMessage('LOG:fill multi n=' + n + ' @ ' + location.origin); } catch(e){}
                for (var i = 0; i < n; i++) {
                    var inp = inputs[i];
                    inp.focus();
                    setValue(inp, otp.charAt(i));
                    fire(inp, otp.charAt(i));
                }
                if (inputs[n - 1]) inputs[n - 1].blur();
            }

            function check() {
                if (document.querySelector(sel)) {
                    try { AndroidOtpBridge.postMessage('DETECTED:' + location.origin); } catch(e){}
                    return true;
                }
                return false;
            }

            try { AndroidOtpBridge.postMessage('READY:' + location.origin); } catch(e){}

            AndroidOtpBridge.onmessage = function(ev) {
                var otp = ev.data;
                if (!otp) return;
                fillOtp(otp);
            };

            if (!check()) {
                var obs = new MutationObserver(function() { if (check()) obs.disconnect(); });
                obs.observe(document.documentElement, {childList: true, subtree: true});
                setTimeout(function(){ obs.disconnect(); }, 60000);
            }
        })();
    """.trimIndent()

    /**
     * OTP autofill bridge.
     *
     * Delivers the OTP to every frame (main + cross-origin iframes such as eMudhra,
     * DigiLocker/MeriPehchaan, NPCI, NSDL, CDSL, vSign, Protean) via the modern
     * androidx.webkit APIs. The injected script runs inside each matching frame's
     * own JS context and only sets the value of a locally-detected OTP input.
     * No data flows out.
     */
    @android.annotation.SuppressLint("RequiresFeature")
    private fun setupOtpBridge() {
        val listenerSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        val docStartSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (!listenerSupported || !docStartSupported) {
            Log.w("SmsConsent", "WebView lacks per-frame bridge features; main-frame only")
            return
        }
        WebViewCompat.addWebMessageListener(
            webView, "AndroidOtpBridge", allowedOriginRules, otpBridgeListener
        )
        WebViewCompat.addDocumentStartJavaScript(webView, otpBridgeScript, allowedOriginRules)
    }

    private fun broadcastOtpToFrames(otp: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        synchronized(otpReplyProxies) {
            otpReplyProxies.forEach { proxy ->
                try {
                    proxy.postMessage(otp)
                } catch (e: Exception) {
                    Log.w("SmsConsent", "replyProxy post failed", e)
                }
            }
        }
    }

    /** web view configuration/setup **/
    fun setupWebView(
        documentId: String,
        identifier: String,
        tokenId: String,
        environment: String
    ):WebView {
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        webView = WebView(this).apply {
            setupWebViewClient()
            isFocusable = true
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                saveFormData = false
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                javaScriptCanOpenWindowsAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                setSupportMultipleWindows(true)
                setGeolocationEnabled(true)
                setGeolocationDatabasePath(context.filesDir.path)
            }
            loadUrl(getUrl(
                environment = environment,
                documentId = documentId, // documentId/NachId/KycId
                identifier = identifier, // identifier --> email/phone number
                tokenId = tokenId // tokenId to by pass 1st factor authentication
            )) // Load a URL
        }

        webView.clearFormData()
        webView.clearHistory()
        webView.clearCache(true)
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.requestFocus(View.FOCUS_DOWN)
        setupOtpBridge()
        startSmsUserConsent()
        return webView
    }

    /** Handle web view callbacks **/
    private fun WebView.setupWebViewClient(){
        webViewClient = object :WebViewClient(){
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url.toString()
                if (url.contains(YOUR_REDIRECTION_URL)){
                    val uri = Uri.parse(request?.url.toString())
                    parseResult(uri)
                }
                return super.shouldOverrideUrlLoading(view, request)
            }

        }

        webChromeClient = object :WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                geoLocationOrigin = origin
                geoLocationPermissionCallback = callback
                if (
                    ContextCompat.checkSelfPermission(this@TestWebviewActivity, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_DENIED
                    || ContextCompat.checkSelfPermission(this@TestWebviewActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_DENIED
                ) {
                    val permissionsList = arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                    geoPermissionLauncher.launch(permissionsList)
                } else {
                    callback?.invoke(origin, true, false)
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                pendingPermissionRequest = request
                request?.resources?.forEach {
                    Log.d("TestCheck", it)
                }
                // Check if all necessary permissions are granted
                if (hasAllPermissions()) {
                    request?.grant(request.resources)
                } else {
                    // Request permissions from the user
                    permissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.CAMERA,
                            Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null) // Cancel any previous callbacks
                fileChooserCallback = filePathCallback

                /** create chooser option for camera or file manager **/
                val takePictureIntent = getCameraIntent()

                val contentSelectionIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*" // Allow all file types
                }
                // Combine intents in a chooser
                val intentArray = takePictureIntent?.let { arrayOf(it) }
                val chooserIntent = Intent(Intent.ACTION_CHOOSER).apply {
                    putExtra(Intent.EXTRA_INTENT, contentSelectionIntent)
                    putExtra(Intent.EXTRA_TITLE, "Choose an option")
                    putExtra(Intent.EXTRA_INITIAL_INTENTS, intentArray)
                }

                fileChooserLauncher.launch(chooserIntent)
                return true
            }
        }
    }


    /**
     *  Url construction pass required data
     */
    fun getUrl(environment: String, documentId:String,identifier:String, tokenId:String): String {

        val baseUrl = if (environment.equals("PRODUCTION", true)) {
            "https://app.digio.in"
        } else {
            "https://ext.digio.in"
        }
        val logo = "https://www.digio.in/images/digio_blue.png" // corporate logo
        val primaryColor = "#0261B0"
        val secondaryColor = "#141414"
        val fontUrl = "https://fonts.googleapis.com/css2?family=Unbounded:wght@200&display=swap"
        val fontFamily = "Unbounded"
        val fontFormat = ""

        val txnId = Math.random().toString() // random number

        val urlBuilder = StringBuilder(baseUrl)
        urlBuilder.append("/#/gateway/login/").append(documentId).append("/")
            .append(txnId).append("/").append(identifier)
        val params = HashMap<String, String>()
        if (!TextUtils.isEmpty(logo)) {
            params["logo"] = logo
        }
        if (!TextUtils.isEmpty(tokenId)) {
            params["token_id"] = tokenId
        }
        val colorObject = JSONObject()

        if (!TextUtils.isEmpty(primaryColor)) {
            colorObject.put(
                "PRIMARY_COLOR", primaryColor
            )
        }
        if (!TextUtils.isEmpty(secondaryColor) ) {
            colorObject.put(
                "SECONDARY_COLOR", secondaryColor
            )
        }
        if (!TextUtils.isEmpty(fontFamily)) {
            colorObject.put(
                "FONT_FAMILY", fontFamily
            )
        }
        if (!TextUtils.isEmpty(fontUrl)) {
            colorObject.put(
                "FONT_URL", fontUrl
            )
        }
        if (!TextUtils.isEmpty(fontFormat)) {
            colorObject.put(
                "FONT_FORMAT", fontFormat
            )
        }
        try {
            params["theme"] =
                URLEncoder.encode(colorObject.toString(), StandardCharsets.UTF_8.toString())
        } catch (ignore: Exception) {

        }

        params["redirect_url"] = "https://${YOUR_REDIRECTION_URL}"

        var initialised = false
        for ((key, value) in params) {
            urlBuilder.append(if (initialised) "&" else "?")
            initialised = true
            urlBuilder.append(key).append("=").append(value)
        }
        Log.d("Construct_Url","$urlBuilder")
        return urlBuilder.toString()
    }

    /**
     *  Parse result and redirect your screen as per your requirement
     */
    fun parseResult(uri: Uri){
        val status = uri.getQueryParameter("status")
        val digioDocId = uri.getQueryParameter("digio_doc_id")
        val message = uri.getQueryParameter("message")
        println("DigioResponse: status $status message $message")

        // From here you can navigate to your required screen
        val resultIntent = Intent()
        resultIntent.putExtra("result_key", uri.toString())
        setResult(RESULT_OK, resultIntent)
        finish()
    }

    /**
     *  Helper method to check if all permissions are granted.
     *  Add all required permission as per your requirement
     * */
    private fun hasAllPermissions(): Boolean {
        val permissions = listOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )

        return permissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    /** Create file in app inter cache **/
    private fun createImageFile(): File {
        // Use the internal cache directory for temporary storage
        val storageDir = cacheDir
        return File.createTempFile(
            "IMG_${System.currentTimeMillis()}_", /* prefix */
            ".jpg", /* suffix */
            storageDir /* directory */
        )
    }

    /** Configure camera intent to capture image **/
    private fun getCameraIntent(): Intent? {
        val takePictureIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (takePictureIntent.resolveActivity(packageManager) != null) {
            try {
                val photoFile = createImageFile()
                cameraImageUri = FileProvider.getUriForFile(
                    this,
                    "${applicationContext.packageName}.fileprovider",
                    photoFile
                )
                takePictureIntent.putExtra(MediaStore.EXTRA_OUTPUT, cameraImageUri)
                return takePictureIntent
            } catch (e: IOException) {
                e.printStackTrace()
            }
        }
        return null
    }
}
