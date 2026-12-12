package com.example.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ArtistProfile
import com.example.data.PaintingOrder
import com.example.data.StudioRepository
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

sealed interface StudioCloudUiState {
    data object Loading : StudioCloudUiState
    data class Ready(
        val currentUserUid: String,
        val displayName: String,
        val email: String,
        val photoUrl: String,
        val isAdmin: Boolean,
        val orders: List<PaintingOrder>,
        val artists: List<ArtistProfile>,
        val adminUids: Set<String>,
        val revision: Long
    ) : StudioCloudUiState {
        fun toBridgeJson(): String {
            val ordersArr = JSONArray()
            orders.forEach { ordersArr.put(it.toWebJson()) }

            val artistsArr = JSONArray()
            artists.forEach { profile ->
                val isProfileAdmin = profile.email.equals(StudioRepository.BOOTSTRAPPED_ADMIN_EMAIL, ignoreCase = true) ||
                    adminUids.contains(profile.userId.ifBlank { profile.id })
                artistsArr.put(profile.toJson(isProfileAdmin))
            }

            return JSONObject().apply {
                put("ready", true)
                put("revision", revision)
                put("user", JSONObject().apply {
                    put("uid", currentUserUid)
                    put("displayName", displayName)
                    put("email", email)
                    put("photoUrl", photoUrl)
                    put("isAdmin", isAdmin)
                    put("role", if (isAdmin) "admin" else "artist")
                    put("isBootstrappedAdmin", email.equals(StudioRepository.BOOTSTRAPPED_ADMIN_EMAIL, ignoreCase = true))
                })
                put("orders", ordersArr)
                put("artists", artistsArr)
            }.toString()
        }
    }
    data class Error(val message: String) : StudioCloudUiState
}

class StudioViewModel(
    private val repository: StudioRepository,
    private val currentUser: FirebaseUser
) : ViewModel() {

    private val _cloudState = MutableStateFlow<StudioCloudUiState>(StudioCloudUiState.Loading)
    val cloudState: StateFlow<StudioCloudUiState> = _cloudState.asStateFlow()

    private val _toastEvent = MutableStateFlow<String?>(null)
    val toastEvent: StateFlow<String?> = _toastEvent.asStateFlow()

    private var isAdminCached: Boolean = repository.isBootstrappedAdmin(currentUser)
    private var observationJob: Job? = null
    private var revisionCounter: Long = 0L

    init {
        initializeSession()
    }

    fun initializeSession() {
        observationJob?.cancel()
        observationJob = viewModelScope.launch {
            _cloudState.value = StudioCloudUiState.Loading
            val syncResult = repository.syncCurrentUserProfile(currentUser)
            val resolvedAdmin = syncResult.getOrElse {
                Log.w(TAG, "Profile sync warning, falling back to token check", it)
                repository.isBootstrappedAdmin(currentUser)
            }
            isAdminCached = resolvedAdmin

            val uid = currentUser.uid
            val displayName = currentUser.displayName?.takeIf { it.isNotBlank() }
                ?: currentUser.email?.substringBefore("@")?.takeIf { it.isNotBlank() }
                ?: "Họa sĩ"
            val email = currentUser.email ?: ""
            val photoUrl = currentUser.photoUrl?.toString() ?: ""

            combine(
                repository.observeOrders(uid, resolvedAdmin),
                repository.observeArtists(uid, resolvedAdmin),
                repository.observeAdminUids(uid, resolvedAdmin)
            ) { orders, artists, adminUids ->
                revisionCounter += 1
                StudioCloudUiState.Ready(
                    currentUserUid = uid,
                    displayName = displayName,
                    email = email,
                    photoUrl = photoUrl,
                    isAdmin = resolvedAdmin,
                    orders = orders,
                    artists = artists,
                    adminUids = adminUids,
                    revision = revisionCounter
                )
            }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val rootError = firestoreError ?: error
                    Log.w(TAG, "Error observing studio data", rootError)
                    _cloudState.value = StudioCloudUiState.Error(
                        rootError.localizedMessage ?: "Không thể đồng bộ dữ liệu Cloud Firestore."
                    )
                }
                .collect { readyState ->
                    _cloudState.value = readyState
                }
        }
    }

    fun stopListeners() {
        observationJob?.cancel()
        observationJob = null
    }

    fun upsertOrder(orderJson: String) {
        viewModelScope.launch {
            val result = repository.upsertOrder(orderJson, isAdminCached)
            result.onFailure { err ->
                _toastEvent.value = "Lỗi lưu đơn lên Cloud: ${err.localizedMessage ?: "Không có quyền chỉnh sửa đơn đã chốt"}"
            }
        }
    }

    fun upsertOrdersBatch(ordersJsonArray: String) {
        viewModelScope.launch {
            val result = repository.upsertOrdersBatch(ordersJsonArray, isAdminCached)
            result.onFailure { err ->
                _toastEvent.value = "Lỗi lưu hàng loạt lên Cloud: ${err.localizedMessage ?: "Vui lòng thử lại"}"
            }
        }
    }

    fun deleteOrders(idsJson: String) {
        viewModelScope.launch {
            val ids = try {
                val arr = JSONArray(idsJson)
                List(arr.length()) { arr.optString(it, "") }.filter { it.isNotBlank() }
            } catch (_: Exception) {
                emptyList()
            }
            if (ids.isEmpty()) return@launch
            val result = repository.deleteOrders(ids)
            result.onFailure { err ->
                _toastEvent.value = "Không thể xóa đơn: ${err.localizedMessage ?: "Đơn đã thanh toán chỉ quản trị viên mới được xóa"}"
            }
        }
    }

    fun setDelegatedAdmin(targetUid: String, email: String, displayName: String, makeAdmin: Boolean) {
        if (!isAdminCached) return
        viewModelScope.launch {
            val result = repository.setDelegatedAdmin(targetUid, email, displayName, makeAdmin)
            result.onSuccess {
                _toastEvent.value = if (makeAdmin) {
                    "Đã cấp quyền Quản trị viên cho $displayName"
                } else {
                    "Đã thu hồi quyền Quản trị viên của $displayName"
                }
            }.onFailure { err ->
                _toastEvent.value = "Không thể cập nhật quyền: ${err.localizedMessage ?: "Thử lại sau"}"
            }
        }
    }

    fun deleteArtistAccount(
        targetUid: String,
        email: String,
        displayName: String,
        deleteOrders: Boolean
    ) {
        if (!isAdminCached) return
        viewModelScope.launch {
            val result = repository.deleteArtistAccount(targetUid, email, deleteOrders)
            result.onSuccess {
                val label = displayName.ifBlank { email.ifBlank { "họa sĩ" } }
                _toastEvent.value = if (deleteOrders) {
                    "Đã xóa tài khoản và toàn bộ đơn của $label"
                } else {
                    "Đã xóa tài khoản $label"
                }
            }.onFailure { err ->
                _toastEvent.value = "Không thể xóa tài khoản: ${err.localizedMessage ?: "Thử lại sau"}"
            }
        }
    }

    fun deleteOwnAccount(
        deleteOrders: Boolean,
        onAccountDeleted: () -> Unit
    ) {
        viewModelScope.launch {
            stopListeners()
            val result = repository.deleteOwnAccount(deleteOrders, isAdminCached)
            result.onSuccess {
                onAccountDeleted()
            }.onFailure { err ->
                _toastEvent.value = "Không thể xóa tài khoản: ${err.localizedMessage ?: "Thử lại sau"}"
                initializeSession()
            }
        }
    }

    fun isAdmin(): Boolean = isAdminCached

    fun consumeToastEvent() {
        _toastEvent.value = null
    }

    override fun onCleared() {
        stopListeners()
        super.onCleared()
    }

    private companion object {
        const val TAG = "StudioViewModel"
    }
}
