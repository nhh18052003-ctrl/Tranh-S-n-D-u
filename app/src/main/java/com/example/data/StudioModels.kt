package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp
import org.json.JSONObject

@Keep
@IgnoreExtraProperties
data class ArtistProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val email: String = "",
    val photoUrl: String? = null,
    val role: String = "artist",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toJson(isAdmin: Boolean): JSONObject = JSONObject().apply {
        put("uid", userId.ifBlank { id })
        put("displayName", displayName.ifBlank { email.substringBefore("@").ifBlank { "Họa sĩ" } })
        put("email", email)
        put("photoUrl", photoUrl ?: "")
        put("role", if (isAdmin) "admin" else "artist")
        put("isAdmin", isAdmin)
    }
}

@Keep
@IgnoreExtraProperties
data class AdminRecord(
    @DocumentId val id: String = "",
    val adminUid: String = "",
    val email: String = "",
    val displayName: String = "",
    val grantedBy: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class PaintingOrder(
    @DocumentId val id: String = "",
    val artistId: String = "",
    val artistName: String = "",
    val artistEmail: String = "",
    val orderDate: String = "",
    val deadline: String = "",
    val paintingTitle: String = "",
    val lengthCm: Double = 0.0,
    val widthCm: Double = 0.0,
    val phone: String = "",
    val address: String = "",
    val status: String = "Đang vẽ",
    val revisionNote: String = "",
    val imageData: String? = null,
    val paid: Boolean = false,
    val paidDate: String = "",
    val paidBatchId: String = "",
    val paidBatchLabel: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toWebJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("artistId", artistId)
        put("artistName", artistName.ifBlank { artistEmail.substringBefore("@").ifBlank { "Họa sĩ" } })
        put("artistEmail", artistEmail)
        put("orderDate", orderDate)
        put("deadline", deadline)
        put("paintingTitle", paintingTitle)
        put("lengthCm", lengthCm)
        put("widthCm", widthCm)
        put("phone", phone)
        put("address", address)
        put("status", status)
        put("revisionNote", revisionNote)
        put("imageData", imageData ?: "")
        put("isPaid", paid)
        put("paidDate", paidDate)
        put("paidBatchId", paidBatchId)
        put("paidBatchLabel", paidBatchLabel)
        put("createdAt", (createdAt ?: updatedAt ?: Timestamp.now()).toDate().time)
    }
}
