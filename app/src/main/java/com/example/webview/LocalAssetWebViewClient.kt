package com.example.webview

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.example.R

/**
 * Serves local assets from a clean virtual HTTPS origin so IndexedDB, localStorage,
 * and cross-origin Drive/Sheets fetch requests work reliably without file:// restrictions.
 */
class LocalAssetWebViewClient(
    private val context: Context,
    private val onPageReady: () -> Unit,
    private val onMainFrameError: (String) -> Unit
) : WebViewClient() {

    companion object {
        const val APP_HOST = "appassets.androidplatform.net"
        const val ASSET_PREFIX = "/assets/"
        const val ENTRY_URL = "https://$APP_HOST${ASSET_PREFIX}index.html"
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val uri = request?.url ?: return null
        if (uri.scheme == "https" && uri.host == APP_HOST) {
            val path = uri.path ?: return emptyNoContentResponse()
            if (path == "/favicon.ico") {
                return emptyNoContentResponse()
            }
            if (path.startsWith(ASSET_PREFIX)) {
                val assetRelativePath = path.removePrefix(ASSET_PREFIX)
                return try {
                    val stream = context.assets.open(assetRelativePath)
                    val mime = guessMimeType(assetRelativePath)
                    WebResourceResponse(mime, "UTF-8", stream)
                } catch (_: Exception) {
                    emptyNoContentResponse()
                }
            }
            return emptyNoContentResponse()
        }
        return super.shouldInterceptRequest(view, request)
    }

    private fun emptyNoContentResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            204,
            "No Content",
            emptyMap(),
            java.io.ByteArrayInputStream(ByteArray(0))
        )
    }

    override fun shouldOverrideUrlLoading(
        view: WebView?,
        request: WebResourceRequest?
    ): Boolean {
        val uri = request?.url ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false

        if (scheme == "https" && uri.host == APP_HOST) {
            return false
        }

        if (scheme == "tel") {
            launchExternalIntent(
                Intent(Intent.ACTION_DIAL, uri),
                R.string.no_dialer_found
            )
            return true
        }

        if (scheme == "mailto" || scheme == "http" || scheme == "https") {
            launchExternalIntent(
                Intent(Intent.ACTION_VIEW, uri),
                R.string.no_browser_found
            )
            return true
        }

        return false
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        onPageReady()
    }

    override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: WebResourceError?
    ) {
        super.onReceivedError(view, request, error)
        if (request?.isForMainFrame == true) {
            onMainFrameError(error?.description?.toString() ?: "Load error")
        }
    }

    private fun launchExternalIntent(intent: Intent, errorResId: Int) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, context.getString(errorResId), Toast.LENGTH_SHORT).show()
        }
    }

    private fun guessMimeType(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".js") -> "application/javascript"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".woff2") -> "font/woff2"
            else -> "application/octet-stream"
        }
    }
}
