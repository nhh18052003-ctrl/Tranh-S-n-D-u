package com.example.drive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.util.Base64
import android.util.Log
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

sealed class DriveAuthOutcome {
    data class Authorized(val accessToken: String) : DriveAuthOutcome()
    data class NeedsConsent(val intentSender: IntentSender) : DriveAuthOutcome()
    data class Failed(val message: String) : DriveAuthOutcome()
}

data class DriveSyncResult(
    val ok: Boolean,
    val dataJson: String? = null,
    val message: String
)

/**
 * Lightweight 1-tap Google Drive OAuth2 + REST API v3 sync manager.
 * Uses least-privilege `drive.file` scope to store orders and original painting images
 * inside the user's own `QuanLyDonTranhSonDau/AnhTranhMau` folder.
 */
class GoogleDriveSyncManager(private val context: Context) {

    companion object {
        private const val TAG = "DriveSync"
        private const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        private const val PREFS_NAME = "studio_ui_prefs"
        private const val KEY_DRIVE_CONNECTED = "drive_oauth_connected"
        private const val ROOT_FOLDER_NAME = "QuanLyDonTranhSonDau"
        private const val IMG_FOLDER_NAME = "AnhTranhMau"
        private const val DATA_FILE_NAME = "orders_backup.json"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isConnected(): Boolean = prefs.getBoolean(KEY_DRIVE_CONNECTED, false)

    fun markConnected(connected: Boolean) {
        prefs.edit().putBoolean(KEY_DRIVE_CONNECTED, connected).apply()
    }

    suspend fun authorize(activity: Activity): DriveAuthOutcome {
        return try {
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
                .build()
            val result = Identity.getAuthorizationClient(activity).authorize(request).await()
            if (result.hasResolution()) {
                val pendingIntent = result.pendingIntent
                if (pendingIntent != null) {
                    DriveAuthOutcome.NeedsConsent(pendingIntent.intentSender)
                } else {
                    DriveAuthOutcome.Failed("Không thể mở màn hình cấp quyền Google Drive.")
                }
            } else {
                val token = result.accessToken
                if (!token.isNullOrBlank()) {
                    markConnected(true)
                    DriveAuthOutcome.Authorized(token)
                } else {
                    DriveAuthOutcome.Failed("Không nhận được mã truy cập Google Drive.")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Drive authorization failed", e)
            DriveAuthOutcome.Failed(e.localizedMessage ?: "Kết nối Google Drive thất bại.")
        }
    }

    fun extractTokenFromConsentResult(activity: Activity, data: Intent?): DriveAuthOutcome {
        if (data == null) return DriveAuthOutcome.Failed("Đã hủy cấp quyền Google Drive.")
        return try {
            val result = Identity.getAuthorizationClient(activity)
                .getAuthorizationResultFromIntent(data)
            val token = result.accessToken
            if (!token.isNullOrBlank()) {
                markConnected(true)
                DriveAuthOutcome.Authorized(token)
            } else {
                DriveAuthOutcome.Failed("Không nhận được quyền truy cập Google Drive.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read consent intent", e)
            DriveAuthOutcome.Failed("Cấp quyền Google Drive chưa hoàn tất.")
        }
    }

    suspend fun pushOrders(accessToken: String, ordersJson: String): DriveSyncResult =
        withContext(Dispatchers.IO) {
            try {
                val ordersArray = JSONArray(ordersJson)
                val rootFolderId = findOrCreateFolder(accessToken, ROOT_FOLDER_NAME, null)
                var imgFolderId: String? = null

                for (i in 0 until ordersArray.length()) {
                    val order = ordersArray.optJSONObject(i) ?: continue
                    val imgData = order.optString("imageData", "")
                    if (imgData.startsWith("data:image/")) {
                        if (imgFolderId == null) {
                            imgFolderId = findOrCreateFolder(accessToken, IMG_FOLDER_NAME, rootFolderId)
                        }
                        val orderId = order.optString("id", "tranh_$i")
                        val uploadedUrl = uploadBase64Image(accessToken, imgFolderId, "tranh_$orderId", imgData)
                        if (uploadedUrl != null) {
                            order.put("imageData", uploadedUrl)
                        }
                    }
                }

                val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val backupPayload = JSONObject().apply {
                    put("ok", true)
                    put("updatedAt", isoFormat.format(Date()))
                    put("orders", ordersArray)
                }.toString()

                val existingFileId = findFileId(accessToken, DATA_FILE_NAME, rootFolderId, null)
                if (existingFileId != null) {
                    updateMediaFile(accessToken, existingFileId, "application/json", backupPayload.toByteArray(Charsets.UTF_8))
                } else {
                    createMultipartFile(
                        accessToken = accessToken,
                        name = DATA_FILE_NAME,
                        parentId = rootFolderId,
                        mimeType = "application/json",
                        bytes = backupPayload.toByteArray(Charsets.UTF_8)
                    )
                }

                markConnected(true)
                DriveSyncResult(
                    ok = true,
                    dataJson = ordersArray.toString(),
                    message = "Đã đồng bộ ${ordersArray.length()} đơn lên Google Drive"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Drive push failed", e)
                DriveSyncResult(
                    ok = false,
                    message = e.localizedMessage ?: "Không thể đẩy dữ liệu lên Google Drive."
                )
            }
        }

    suspend fun pullOrders(accessToken: String): DriveSyncResult =
        withContext(Dispatchers.IO) {
            try {
                val rootFolderId = findFileId(accessToken, ROOT_FOLDER_NAME, null, FOLDER_MIME)
                    ?: return@withContext DriveSyncResult(
                        ok = true,
                        dataJson = "[]",
                        message = "Drive chưa có bản sao lưu nào"
                    )

                val backupFileId = findFileId(accessToken, DATA_FILE_NAME, rootFolderId, null)
                    ?: return@withContext DriveSyncResult(
                        ok = true,
                        dataJson = "[]",
                        message = "Drive chưa có tệp dữ liệu đơn hàng"
                    )

                val rawJson = downloadFileText(accessToken, backupFileId)
                val parsed = JSONObject(rawJson)
                val ordersArray = parsed.optJSONArray("orders") ?: JSONArray()
                markConnected(true)
                DriveSyncResult(
                    ok = true,
                    dataJson = ordersArray.toString(),
                    message = "Đã tải ${ordersArray.length()} đơn từ Google Drive"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Drive pull failed", e)
                DriveSyncResult(
                    ok = false,
                    message = e.localizedMessage ?: "Không thể tải dữ liệu từ Google Drive."
                )
            }
        }

    private fun findOrCreateFolder(accessToken: String, name: String, parentId: String?): String {
        val existing = findFileId(accessToken, name, parentId, FOLDER_MIME)
        if (existing != null) return existing

        val body = JSONObject().apply {
            put("name", name)
            put("mimeType", FOLDER_MIME)
            if (parentId != null) put("parents", JSONArray().put(parentId))
        }
        val response = executeRequest(
            urlStr = "https://www.googleapis.com/drive/v3/files?fields=id",
            method = "POST",
            accessToken = accessToken,
            contentType = "application/json; charset=UTF-8",
            body = body.toString().toByteArray(Charsets.UTF_8)
        )
        return JSONObject(response).getString("id")
    }

    private fun findFileId(
        accessToken: String,
        name: String,
        parentId: String?,
        mimeType: String?
    ): String? {
        val escapedName = name.replace("'", "\\'")
        val clauses = mutableListOf("name='$escapedName'", "trashed=false")
        if (parentId != null) clauses.add("'$parentId' in parents")
        if (mimeType != null) clauses.add("mimeType='$mimeType'")
        val query = URLEncoder.encode(clauses.joinToString(" and "), "UTF-8")
        val url = "https://www.googleapis.com/drive/v3/files?q=$query&fields=files(id,name)&spaces=drive&pageSize=1"
        val response = executeRequest(urlStr = url, method = "GET", accessToken = accessToken)
        val files = JSONObject(response).optJSONArray("files") ?: return null
        return if (files.length() > 0) files.getJSONObject(0).optString("id").takeIf { it.isNotBlank() } else null
    }

    private fun uploadBase64Image(
        accessToken: String,
        imgFolderId: String,
        baseName: String,
        dataUri: String
    ): String? {
        return try {
            val regex = Regex("^data:(image/[a-zA-Z0-9.+-]+);base64,(.+)$")
            val match = regex.matchEntire(dataUri)
            val mime = match?.groupValues?.get(1) ?: "image/jpeg"
            val rawBase64 = match?.groupValues?.get(2) ?: dataUri
            val ext = when {
                mime.contains("png", ignoreCase = true) -> "png"
                mime.contains("webp", ignoreCase = true) -> "webp"
                else -> "jpg"
            }
            val bytes = Base64.decode(rawBase64, Base64.DEFAULT)
            val fileId = createMultipartFile(
                accessToken = accessToken,
                name = "$baseName.$ext",
                parentId = imgFolderId,
                mimeType = mime,
                bytes = bytes
            )
            // Make image viewable via direct URL so thumbnails render across devices without expiring tokens
            runCatching {
                val perm = JSONObject().apply {
                    put("role", "reader")
                    put("type", "anyone")
                }
                executeRequest(
                    urlStr = "https://www.googleapis.com/drive/v3/files/$fileId/permissions",
                    method = "POST",
                    accessToken = accessToken,
                    contentType = "application/json; charset=UTF-8",
                    body = perm.toString().toByteArray(Charsets.UTF_8)
                )
            }
            "https://lh3.googleusercontent.com/d/$fileId=s0"
        } catch (e: Exception) {
            Log.w(TAG, "Image upload skipped: ${e.message}")
            null
        }
    }

    private fun createMultipartFile(
        accessToken: String,
        name: String,
        parentId: String,
        mimeType: String,
        bytes: ByteArray
    ): String {
        val boundary = "tranhsondau_${System.currentTimeMillis()}"
        val metadata = JSONObject().apply {
            put("name", name)
            put("parents", JSONArray().put(parentId))
        }.toString()

        val out = ByteArrayOutputStream()
        out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
        out.write("Content-Type: application/json; charset=UTF-8\r\n\r\n".toByteArray(Charsets.UTF_8))
        out.write(metadata.toByteArray(Charsets.UTF_8))
        out.write("\r\n--$boundary\r\n".toByteArray(Charsets.UTF_8))
        out.write("Content-Type: $mimeType\r\n\r\n".toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.write("\r\n--$boundary--".toByteArray(Charsets.UTF_8))

        val response = executeRequest(
            urlStr = "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id",
            method = "POST",
            accessToken = accessToken,
            contentType = "multipart/related; boundary=$boundary",
            body = out.toByteArray()
        )
        return JSONObject(response).getString("id")
    }

    private fun updateMediaFile(
        accessToken: String,
        fileId: String,
        mimeType: String,
        bytes: ByteArray
    ) {
        executeRequest(
            urlStr = "https://www.googleapis.com/upload/drive/v3/files/$fileId?uploadType=media",
            method = "PATCH",
            accessToken = accessToken,
            contentType = mimeType,
            body = bytes
        )
    }

    private fun downloadFileText(accessToken: String, fileId: String): String {
        return executeRequest(
            urlStr = "https://www.googleapis.com/drive/v3/files/$fileId?alt=media",
            method = "GET",
            accessToken = accessToken
        )
    }

    private fun executeRequest(
        urlStr: String,
        method: String,
        accessToken: String,
        contentType: String? = null,
        body: ByteArray? = null
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $accessToken")
            if (method == "PATCH") {
                requestMethod = "POST"
                setRequestProperty("X-HTTP-Method-Override", "PATCH")
            } else {
                requestMethod = method
            }
            if (contentType != null) {
                setRequestProperty("Content-Type", contentType)
            }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Google Drive HTTP $code")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
