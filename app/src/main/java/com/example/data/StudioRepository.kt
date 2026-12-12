package com.example.data

import android.content.Context
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class StudioRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    companion object {
        const val BOOTSTRAPPED_ADMIN_EMAIL = "nhh18052003@gmail.com"
        private val ID_REGEX = Regex("^[a-zA-Z0-9_\\-]{1,128}$")
        private val ALLOWED_STATUSES = setOf(
            "Đang vẽ",
            "Chờ duyệt",
            "Khách báo sửa",
            "Hoàn thành",
            "Đã giao"
        )
        private const val MAX_IMAGE_CHARS = 255_000
    }

    private fun requireUserId(): String {
        return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Người dùng cần đăng nhập Google trước khi truy cập dữ liệu.")
    }

    fun isBootstrappedAdmin(user: FirebaseUser?): Boolean {
        if (user == null) return false
        return user.email.equals(BOOTSTRAPPED_ADMIN_EMAIL, ignoreCase = true) && user.isEmailVerified
    }

    /**
     * Ensures /users/{uid} exists with base role "artist" and resolves whether this account
     * holds verified admin privileges (bootstrapped admin email or /admins/{uid} entry).
     */
    suspend fun syncCurrentUserProfile(user: FirebaseUser): Result<Boolean> {
        val uid = user.uid
        val userPath = "users/$uid"
        return try {
            val activeUid = requireUserId()
            check(activeUid == uid) { "Phiên đăng nhập đã thay đổi." }

            val displayName = (user.displayName?.trim()?.takeIf { it.isNotBlank() }
                ?: user.email?.substringBefore("@")?.trim()?.takeIf { it.isNotBlank() }
                ?: "Họa sĩ").take(100)
            val email = (user.email ?: "").trim().take(160)
            val photoUrl = user.photoUrl?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(1000)

            val docRef = db.collection("users").document(uid)
            val existing = docRef.get().await()
            if (existing.exists()) {
                val updatePayload = linkedMapOf<String, Any?>(
                    "displayName" to displayName,
                    "email" to email,
                    "photoUrl" to photoUrl,
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                docRef.update(updatePayload).await()
            } else {
                val createPayload = linkedMapOf<String, Any?>(
                    "userId" to uid,
                    "displayName" to displayName,
                    "email" to email,
                    "photoUrl" to photoUrl,
                    "role" to "artist",
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                docRef.set(createPayload).await()
            }

            val isAdmin = if (isBootstrappedAdmin(user)) {
                true
            } else {
                try {
                    db.collection("admins").document(uid).get().await().exists()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            }
            Result.success(isAdmin)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, userPath)
            Result.failure(e)
        }
    }

    fun observeOrders(uid: String, isAdmin: Boolean): Flow<List<PaintingOrder>> = flow {
        val activeUid = requireUserId()
        check(activeUid == uid) { "Phiên đăng nhập không khớp." }
        val query = if (isAdmin) {
            db.collection("orders")
        } else {
            db.collection("orders").whereEqualTo("artistId", uid)
        }
        emitAll(
            query.snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        PaintingOrder::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val ex = firestoreError ?: (error as? Exception)
                    if (ex != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(ex, OperationType.LIST, "orders")
                    }
                    throw error
                }
        )
    }

    fun observeArtists(uid: String, isAdmin: Boolean): Flow<List<ArtistProfile>> {
        if (!isAdmin) return flowOf(emptyList())
        return flow {
            val activeUid = requireUserId()
            check(activeUid == uid) { "Phiên đăng nhập không khớp." }
            emitAll(
                db.collection("users")
                    .snapshots()
                    .map { snapshot ->
                        snapshot.toObjects(
                            ArtistProfile::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                        ).sortedBy { it.displayName.lowercase() }
                    }
                    .catch { error ->
                        val firestoreError = generateSequence(error) { it.cause }
                            .filterIsInstance<FirebaseFirestoreException>()
                            .firstOrNull()
                        if (firestoreError == null && error is CancellationException) throw error
                        val ex = firestoreError ?: (error as? Exception)
                        if (ex != null && auth.currentUser?.uid == uid) {
                            handleFirestoreError(ex, OperationType.LIST, "users")
                        }
                        throw error
                    }
            )
        }
    }

    fun observeAdminUids(uid: String, isAdmin: Boolean): Flow<Set<String>> {
        if (!isAdmin) return flowOf(emptySet())
        return flow {
            val activeUid = requireUserId()
            check(activeUid == uid) { "Phiên đăng nhập không khớp." }
            emitAll(
                db.collection("admins")
                    .snapshots()
                    .map { snapshot -> snapshot.documents.map { it.id }.toSet() }
                    .catch { error ->
                        val firestoreError = generateSequence(error) { it.cause }
                            .filterIsInstance<FirebaseFirestoreException>()
                            .firstOrNull()
                        if (firestoreError == null && error is CancellationException) throw error
                        val ex = firestoreError ?: (error as? Exception)
                        if (ex != null && auth.currentUser?.uid == uid) {
                            handleFirestoreError(ex, OperationType.LIST, "admins")
                        }
                        throw error
                    }
            )
        }
    }

    suspend fun upsertOrder(orderJson: String, isAdmin: Boolean): Result<Unit> {
        var docPath = "orders"
        return try {
            val uid = requireUserId()
            val user = auth.currentUser ?: throw IllegalStateException("Chưa đăng nhập.")
            val obj = JSONObject(orderJson)
            val orderId = sanitizeOrderId(obj.optString("id", ""))
            val docRef = db.collection("orders").document(orderId)
            docPath = docRef.path

            val existing = docRef.get().await()
            if (existing.exists()) {
                val updateMap = buildUpdateOrderMap(obj, user)
                docRef.update(updateMap).await()
            } else {
                val createMap = buildCreateOrderMap(obj, uid, user, isAdmin)
                docRef.set(createMap).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun upsertOrdersBatch(ordersJsonArray: String, isAdmin: Boolean): Result<Int> {
        return try {
            val uid = requireUserId()
            val user = auth.currentUser ?: throw IllegalStateException("Chưa đăng nhập.")
            val arr = JSONArray(ordersJsonArray)
            var count = 0
            val chunkSize = 200
            var idx = 0
            while (idx < arr.length()) {
                val end = minOf(idx + chunkSize, arr.length())
                val batch = db.batch()
                for (i in idx until end) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val orderId = sanitizeOrderId(obj.optString("id", ""))
                    val docRef = db.collection("orders").document(orderId)
                    val existing = docRef.get().await()
                    if (existing.exists()) {
                        batch.update(docRef, buildUpdateOrderMap(obj, user))
                    } else {
                        batch.set(docRef, buildCreateOrderMap(obj, uid, user, isAdmin))
                    }
                    count++
                }
                batch.commit().await()
                idx = end
            }
            Result.success(count)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "orders")
            Result.failure(e)
        }
    }

    suspend fun deleteOrders(orderIds: List<String>): Result<Int> {
        return try {
            requireUserId()
            val validIds = orderIds.filter { ID_REGEX.matches(it) }.distinct()
            if (validIds.isEmpty()) return Result.success(0)
            validIds.chunked(200).forEach { chunk ->
                val batch = db.batch()
                chunk.forEach { id ->
                    batch.delete(db.collection("orders").document(id))
                }
                batch.commit().await()
            }
            Result.success(validIds.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, "orders")
            Result.failure(e)
        }
    }

    suspend fun setDelegatedAdmin(
        targetUid: String,
        email: String,
        displayName: String,
        makeAdmin: Boolean
    ): Result<Unit> {
        val safeUid = targetUid.trim()
        val path = "admins/$safeUid"
        return try {
            val uid = requireUserId()
            require(ID_REGEX.matches(safeUid)) { "UID tài khoản không hợp lệ." }
            val docRef = db.collection("admins").document(safeUid)
            if (makeAdmin) {
                val payload = mapOf(
                    "adminUid" to safeUid,
                    "email" to email.trim().take(160),
                    "displayName" to displayName.trim().ifBlank { "Quản trị viên" }.take(100),
                    "grantedBy" to uid,
                    "createdAt" to FieldValue.serverTimestamp()
                )
                docRef.set(payload).await()
            } else {
                docRef.delete().await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, if (makeAdmin) OperationType.CREATE else OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteArtistAccount(
        targetUid: String,
        targetEmail: String,
        deleteOrders: Boolean
    ): Result<Unit> {
        val safeUid = targetUid.trim()
        val path = "users/$safeUid"
        return try {
            val activeUid = requireUserId()
            require(ID_REGEX.matches(safeUid)) { "UID tài khoản không hợp lệ." }
            require(safeUid != activeUid) { "Vui lòng dùng mục Xóa tài khoản để xóa tài khoản đang đăng nhập." }
            require(!targetEmail.trim().equals(BOOTSTRAPPED_ADMIN_EMAIL, ignoreCase = true)) {
                "Không thể xóa tài khoản Quản trị gốc."
            }

            if (deleteOrders) {
                val snap = db.collection("orders")
                    .whereEqualTo("artistId", safeUid)
                    .get()
                    .await()
                val docs = snap.documents
                docs.chunked(200).forEach { chunk ->
                    val batch = db.batch()
                    chunk.forEach { batch.delete(it.reference) }
                    batch.commit().await()
                }
            }

            try {
                db.collection("admins").document(safeUid).delete().await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Target may not have a delegated admin record
            }

            db.collection("users").document(safeUid).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    /**
     * Deletes the signed-in user's own Firestore profile (and optionally their orders)
     * and attempts to delete their Firebase Auth account.
     * Returns true if Firebase Auth deletion succeeded, or false if Firestore data was removed
     * and sign-out is needed because the login session requires recent re-authentication.
     */
    suspend fun deleteOwnAccount(
        deleteOrders: Boolean,
        isAdmin: Boolean
    ): Result<Boolean> {
        var path = "users"
        return try {
            val uid = requireUserId()
            val user = auth.currentUser ?: throw IllegalStateException("Chưa đăng nhập.")
            path = "users/$uid"

            if (deleteOrders) {
                val query = if (isAdmin) {
                    db.collection("orders").whereEqualTo("artistId", uid)
                } else {
                    db.collection("orders")
                        .whereEqualTo("artistId", uid)
                        .whereEqualTo("paid", false)
                }
                val snap = query.get().await()
                snap.documents.chunked(200).forEach { chunk ->
                    val batch = db.batch()
                    chunk.forEach { batch.delete(it.reference) }
                    batch.commit().await()
                }
            }

            try {
                db.collection("admins").document(uid).delete().await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Non-admin or already absent
            }

            db.collection("users").document(uid).delete().await()

            val authDeleted = try {
                user.delete().await()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: FirebaseAuthRecentLoginRequiredException) {
                false
            }
            Result.success(authDeleted)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    private fun sanitizeOrderId(rawId: String): String {
        val cleaned = rawId.trim().replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        return if (cleaned.isNotBlank() && ID_REGEX.matches(cleaned)) {
            cleaned.take(128)
        } else {
            "ord_${System.currentTimeMillis()}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        }
    }

    private fun buildCreateOrderMap(
        obj: JSONObject,
        uid: String,
        user: FirebaseUser,
        isAdmin: Boolean
    ): Map<String, Any> {
        val rawArtistId = obj.optString("artistId", "").trim()
        val effectiveArtistId = if (isAdmin && ID_REGEX.matches(rawArtistId)) rawArtistId else uid
        val defaultName = (user.displayName?.takeIf { it.isNotBlank() }
            ?: user.email?.substringBefore("@")?.takeIf { it.isNotBlank() }
            ?: "Họa sĩ").take(100)
        val rawArtistName = obj.optString("artistName", "").trim()
        val artistName = (if (isAdmin && effectiveArtistId != uid && rawArtistName.isNotBlank()) rawArtistName else defaultName)
            .ifBlank { "Họa sĩ" }.take(100)
        val rawArtistEmail = obj.optString("artistEmail", "").trim()
        val artistEmail = (if (isAdmin && effectiveArtistId != uid && rawArtistEmail.isNotBlank()) rawArtistEmail else (user.email ?: ""))
            .take(160)

        val status = obj.optString("status", "Đang vẽ").let { if (it in ALLOWED_STATUSES) it else "Đang vẽ" }
        val imageData = obj.optString("imageData", "").takeIf { it.isNotBlank() && it.length <= MAX_IMAGE_CHARS }

        val map = linkedMapOf<String, Any?>(
            "artistId" to effectiveArtistId,
            "artistName" to artistName,
            "artistEmail" to artistEmail,
            "orderDate" to obj.optString("orderDate", "").take(20),
            "deadline" to obj.optString("deadline", "").take(20),
            "paintingTitle" to obj.optString("paintingTitle", "Tranh sơn dầu").trim().ifBlank { "Tranh sơn dầu" }.take(200),
            "lengthCm" to obj.optDouble("lengthCm", 0.0).coerceIn(0.0, 10000.0),
            "widthCm" to obj.optDouble("widthCm", 0.0).coerceIn(0.0, 10000.0),
            "phone" to obj.optString("phone", "").trim().take(40),
            "address" to obj.optString("address", "").trim().take(300),
            "status" to status,
            "revisionNote" to obj.optString("revisionNote", "").trim().take(500),
            "imageData" to imageData,
            "paid" to obj.optBoolean("isPaid", obj.optBoolean("paid", false)),
            "paidDate" to obj.optString("paidDate", "").take(20),
            "paidBatchId" to obj.optString("paidBatchId", "").take(128),
            "paidBatchLabel" to obj.optString("paidBatchLabel", "").take(120),
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        @Suppress("UNCHECKED_CAST")
        return map.filterValues { it != null } as Map<String, Any>
    }

    private fun buildUpdateOrderMap(
        obj: JSONObject,
        user: FirebaseUser
    ): Map<String, Any> {
        val status = obj.optString("status", "Đang vẽ").let { if (it in ALLOWED_STATUSES) it else "Đang vẽ" }
        val rawImage = obj.optString("imageData", "")
        val safeImage = if (rawImage.length <= MAX_IMAGE_CHARS) rawImage else null
        val fallbackName = (user.displayName?.takeIf { it.isNotBlank() }
            ?: user.email?.substringBefore("@")?.takeIf { it.isNotBlank() }
            ?: "Họa sĩ").take(100)
        val artistName = obj.optString("artistName", "").trim().ifBlank { fallbackName }.take(100)
        val artistEmail = obj.optString("artistEmail", "").trim().ifBlank { user.email ?: "" }.take(160)

        val map = linkedMapOf<String, Any?>(
            "artistName" to artistName,
            "artistEmail" to artistEmail,
            "orderDate" to obj.optString("orderDate", "").take(20),
            "deadline" to obj.optString("deadline", "").take(20),
            "paintingTitle" to obj.optString("paintingTitle", "Tranh sơn dầu").trim().ifBlank { "Tranh sơn dầu" }.take(200),
            "lengthCm" to obj.optDouble("lengthCm", 0.0).coerceIn(0.0, 10000.0),
            "widthCm" to obj.optDouble("widthCm", 0.0).coerceIn(0.0, 10000.0),
            "phone" to obj.optString("phone", "").trim().take(40),
            "address" to obj.optString("address", "").trim().take(300),
            "status" to status,
            "revisionNote" to obj.optString("revisionNote", "").trim().take(500),
            "imageData" to safeImage,
            "paid" to obj.optBoolean("isPaid", obj.optBoolean("paid", false)),
            "paidDate" to obj.optString("paidDate", "").take(20),
            "paidBatchId" to obj.optString("paidBatchId", "").take(128),
            "paidBatchLabel" to obj.optString("paidBatchLabel", "").take(120),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        @Suppress("UNCHECKED_CAST")
        return map.filterValues { it != null } as Map<String, Any>
    }
}
