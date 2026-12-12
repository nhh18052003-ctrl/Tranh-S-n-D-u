package com.example.webview

import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.core.content.FileProvider
import com.example.R
import java.io.File

/**
 * Native bridge connecting the ColorOS HTML/JS workspace with Android platform capabilities:
 * tactile O-Haptics feedback, dynamic status/navigation bar styling, native clipboard,
 * and zero-permission MediaStore / FileProvider file exports.
 */
class AndroidWebBridge(
    private val context: Context,
    private val hostViewProvider: () -> View?,
    private val onDarkThemeChanged: (Boolean) -> Unit,
    private val onCloudUpsertOrder: (String) -> Unit = {},
    private val onCloudUpsertOrdersBatch: (String) -> Unit = {},
    private val onCloudDeleteOrders: (String) -> Unit = {},
    private val onCloudSetAdminRole: (String, String, String, Boolean) -> Unit = { _, _, _, _ -> },
    private val onCloudDeleteArtist: (String, String, String, Boolean) -> Unit = { _, _, _, _ -> },
    private val onCloudDeleteOwnAccount: (Boolean) -> Unit = {},
    private val onCloudRefresh: () -> Unit = {},
    private val onSignOutRequested: () -> Unit = {},
    private val onRequestSignIn: () -> Unit = {},
    private val onDriveConnect: () -> Unit = {},
    private val onDriveDisconnect: () -> Unit = {},
    private val onDrivePushOrders: (String) -> Unit = {},
    private val onDrivePullOrders: () -> Unit = {},
    private val isDriveConnectedProvider: () -> Boolean = { false }
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun hapticLight() {
        mainHandler.post {
            hostViewProvider()?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    @JavascriptInterface
    fun hapticSelection() {
        mainHandler.post {
            val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.GESTURE_START
            } else {
                HapticFeedbackConstants.KEYBOARD_TAP
            }
            hostViewProvider()?.performHapticFeedback(constant)
        }
    }

    @JavascriptInterface
    fun hapticMedium() {
        mainHandler.post {
            hostViewProvider()?.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        }
    }

    @JavascriptInterface
    fun hapticSuccess() {
        mainHandler.post {
            val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
            hostViewProvider()?.performHapticFeedback(constant)
        }
    }

    @JavascriptInterface
    fun setSystemBarAppearance(isDark: Boolean) {
        mainHandler.post {
            onDarkThemeChanged(isDark)
        }
    }

    @JavascriptInterface
    fun copyText(text: String) {
        mainHandler.post {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("TranhSonDau", text))
        }
    }

    @JavascriptInterface
    fun cloudUpsertOrder(orderJson: String) {
        mainHandler.post { onCloudUpsertOrder(orderJson) }
    }

    @JavascriptInterface
    fun cloudUpsertOrdersBatch(ordersJson: String) {
        mainHandler.post { onCloudUpsertOrdersBatch(ordersJson) }
    }

    @JavascriptInterface
    fun cloudDeleteOrders(idsJson: String) {
        mainHandler.post { onCloudDeleteOrders(idsJson) }
    }

    @JavascriptInterface
    fun cloudSetAdminRole(targetUid: String, email: String, displayName: String, makeAdmin: Boolean) {
        mainHandler.post { onCloudSetAdminRole(targetUid, email, displayName, makeAdmin) }
    }

    @JavascriptInterface
    fun cloudDeleteArtist(targetUid: String, email: String, displayName: String, deleteOrders: Boolean) {
        mainHandler.post { onCloudDeleteArtist(targetUid, email, displayName, deleteOrders) }
    }

    @JavascriptInterface
    fun cloudDeleteOwnAccount(deleteOrders: Boolean) {
        mainHandler.post { onCloudDeleteOwnAccount(deleteOrders) }
    }

    @JavascriptInterface
    fun cloudRefresh() {
        mainHandler.post { onCloudRefresh() }
    }

    @JavascriptInterface
    fun signOut() {
        mainHandler.post { onSignOutRequested() }
    }

    @JavascriptInterface
    fun requestSignIn() {
        mainHandler.post { onRequestSignIn() }
    }

    @JavascriptInterface
    fun driveConnect() {
        mainHandler.post { onDriveConnect() }
    }

    @JavascriptInterface
    fun driveDisconnect() {
        mainHandler.post { onDriveDisconnect() }
    }

    @JavascriptInterface
    fun drivePushOrders(ordersJson: String) {
        mainHandler.post { onDrivePushOrders(ordersJson) }
    }

    @JavascriptInterface
    fun drivePullOrders() {
        mainHandler.post { onDrivePullOrders() }
    }

    @JavascriptInterface
    fun isDriveConnected(): Boolean = isDriveConnectedProvider()

    @JavascriptInterface
    fun exportFile(fileName: String, mimeType: String, content: String, isBase64: Boolean) {
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "export.dat" }
        val bytes = try {
            if (isBase64) Base64.decode(content, Base64.DEFAULT) else content.toByteArray(Charsets.UTF_8)
        } catch (_: Exception) {
            showToast(context.getString(R.string.file_save_error))
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val saved = saveToDownloadsMediaStore(safeName, mimeType, bytes)
            if (saved) {
                showToast(context.getString(R.string.file_saved_message, safeName))
                return
            }
        }
        shareViaFileProvider(safeName, mimeType, bytes)
    }

    @JavascriptInterface
    fun downloadRemoteImage(url: String, fileName: String) {
        mainHandler.post {
            val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "tranh_goc.jpg" }
            val uri = Uri.parse(url)
            try {
                val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                if (dm != null && (uri.scheme == "http" || uri.scheme == "https") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val request = DownloadManager.Request(uri)
                        .setTitle(safeName)
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName)
                    dm.enqueue(request)
                    showToast(context.getString(R.string.file_saved_message, safeName))
                } else {
                    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
            } catch (_: Exception) {
                try {
                    val fallback = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(fallback)
                } catch (_: Exception) {
                    showToast(context.getString(R.string.file_save_error))
                }
            }
        }
    }

    private fun saveToDownloadsMediaStore(fileName: String, mimeType: String, bytes: ByteArray): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun shareViaFileProvider(fileName: String, mimeType: String, bytes: ByteArray) {
        mainHandler.post {
            try {
                val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
                val file = File(exportDir, fileName)
                file.writeBytes(bytes)
                val contentUri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType
                    putExtra(Intent.EXTRA_STREAM, contentUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(
                    shareIntent,
                    context.getString(R.string.share_file_title)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            } catch (_: Exception) {
                showToast(context.getString(R.string.file_save_error))
            }
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}
