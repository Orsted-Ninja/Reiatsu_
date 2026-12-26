package com.storagesense.app.ai.face

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "face_clusters",
    indices = [
        Index(value = ["imagePath"]),
        Index(value = ["personClusterId"])
    ]
)
data class FaceClusterEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val imagePath: String,
    val faceEmbedding: ByteArray, // Store as ByteArray of FloatArray
    val personClusterId: Int = -1, // -1 means unclustered
    val personName: String? = null,
    val thumbnailPath: String? = null
)
