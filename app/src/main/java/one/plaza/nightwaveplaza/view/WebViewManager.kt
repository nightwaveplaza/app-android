package one.plaza.nightwaveplaza.view

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.coroutineScope
import androidx.media3.common.util.UnstableApi
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.plaza.nightwaveplaza.BuildConfig
import one.plaza.nightwaveplaza.R
import one.plaza.nightwaveplaza.api.Json
import one.plaza.nightwaveplaza.updater.WebAppAssetResolver
import org.json.JSONObject
import timber.log.Timber

/**
 * Manages WebView state
 */
@UnstableApi
class WebViewManager(
    private val callback: WebViewCallback,
    @PublishedApi internal val webView: WebView,
    private val lifecycle: Lifecycle,
) {
    private var isLoaded = false
    private var loadInterrupted = false
    private var loadJob: Job? = null
    private val webViewClient = InternalWebViewClient()

    private val webAppRouter = WebAppAssetResolver(webView.context)
    private lateinit var assetLoader: WebViewAssetLoader

    /**
     * Lifecycle observer to manage WebView state
     */
    private val lifeCycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> {
                webView.onResume()
                if (loadInterrupted && !isLoaded) {
                    loadInterrupted = false
                    load()
                }
                emitEvent("app:start", "null")
            }
            Lifecycle.Event.ON_PAUSE -> {
                emitEvent("app:stop", "null")
                if (!isLoaded) {
                    loadJob?.cancel()
                    webView.stopLoading()
                    loadInterrupted = true
                }
                webView.onPause()
            }
            Lifecycle.Event.ON_DESTROY -> destroy()
            else -> {}
        }
    }

    /**
     * Initializes WebView with required settings and interfaces
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun initialize() {
        val context = webView.context

        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
            .addPathHandler("/updates/", WebViewAssetLoader.InternalStoragePathHandler(context, webAppRouter.updatesDir))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            textZoom = 100
            domStorageEnabled = true
            blockNetworkImage = false
            loadsImagesAutomatically = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = if (BuildConfig.PLAZA_URL_OVERRIDE.isNotEmpty()) {
                WebSettings.LOAD_NO_CACHE
            } else {
                WebSettings.LOAD_DEFAULT
            }
        }

        webView.apply {
            addJavascriptInterface(WebAppInterface(callback), "AndroidInterface")
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            webViewClient = this@WebViewManager.webViewClient
        }

        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        lifecycle.addObserver(lifeCycleObserver)
    }

    /**
     * Starts the WebView loading process using either the config URL
     * or fetching the latest from API
     */
    fun load() {
        Timber.d("Load WebView")
        loadInterrupted = false
        loadJob?.cancel()

        if (BuildConfig.PLAZA_URL_OVERRIDE.isNotEmpty()) {
            webView.loadUrl(BuildConfig.PLAZA_URL_OVERRIDE)
            return
        }

        loadJob = lifecycle.coroutineScope.launch(Dispatchers.IO) {
            val urlToLoad = webAppRouter.resolveEntryPointUrl()

            withContext(Dispatchers.Main) {
                Timber.d("Loading URL: $urlToLoad")
                webView.loadUrl(urlToLoad)
            }

            webAppRouter.performCleanup()
        }
    }

    fun destroy() {
        loadJob?.cancel()
        loadJob = null
        isLoaded = false
        webView.apply {
            removeJavascriptInterface("AndroidInterface")
            stopLoading()
            clearHistory()
            removeAllViews()
            loadUrl("about:blank")
            destroy()
        }
        lifecycle.removeObserver(lifeCycleObserver)
    }

    inline fun <reified T> emitEvent(action: String, payload: T) {
        val arg = when (payload) {
            is Boolean, is Number -> payload.toString()
            is String -> JSONObject.quote(payload)
            else -> try {
                Json.mapper.encodeToString(payload)
            } catch (_: Exception) {
                JSONObject.quote(payload.toString())
            }
        }
        webView.post {
            val script = "window.dispatchEvent(new CustomEvent('$action', { detail: $arg }));"
            webView.evaluateJavascript(script, null)
        }
    }

    /**
     * Handles successful WebView load event
     */
    fun onWebViewLoaded() {
        isLoaded = true
        callback.onWebViewLoaded()
    }

    /**
     * Custom WebViewClient to handle page loading and errors
     */
    private inner class InternalWebViewClient : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            return assetLoader.shouldInterceptRequest(request.url)
        }

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            if (!request.isForMainFrame) {
                return false
            }

            val url = request.url
            if (url.toString() == "about:blank" || isInternalUrl(url)) {
                return false
            }

            // Open external links in browser
            try {
                view.context.startActivity(Intent(Intent.ACTION_VIEW, url))
            } catch (_: ActivityNotFoundException) {
                // Device can have no browser at all: removed, disabled or blocked by policy
                Toast.makeText(view.context, R.string.no_app_to_open_link, Toast.LENGTH_SHORT)
                    .show()
            }
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            Timber.d("onPageStarted")
        }

        override fun onPageFinished(view: WebView, url: String) {
            super.onPageFinished(view, url)
            Timber.d("onPageFinished")
            if (url != "about:blank") {
                onWebViewLoaded()
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError
        ) {
            super.onReceivedError(view, request, error)
            if (request.isForMainFrame) {
                Timber.e("Main frame load error: ${error.errorCode} - ${error.description}")
                callback.onWebViewLoadFail()
            }
        }
    }

    private fun isInternalUrl(url: Uri): Boolean {
        if (url.scheme.equals("https", ignoreCase = true) &&
            url.host.equals(APP_ASSETS_HOST, ignoreCase = true)
        ) {
            return true
        }

        // Keep navigation inside WebView when pointing at a local dev server via PLAZA_URL_OVERRIDE
        val overrideUrl = BuildConfig.PLAZA_URL_OVERRIDE
        if (overrideUrl.isNotEmpty()) {
            val overrideUri = overrideUrl.toUri()
            return overrideUri.host != null &&
                url.scheme.equals(overrideUri.scheme, ignoreCase = true) &&
                url.host.equals(overrideUri.host, ignoreCase = true) &&
                effectivePort(url) == effectivePort(overrideUri)
        }

        return false
    }

    private fun effectivePort(uri: Uri): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }

    private companion object {
        private const val APP_ASSETS_HOST = "appassets.androidplatform.net"
    }
}
