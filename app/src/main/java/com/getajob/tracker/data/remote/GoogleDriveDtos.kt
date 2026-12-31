package com.getajob.tracker.data.remote

import kotlinx.serialization.Serializable

@Serializable
data class DriveFileListResponseDto(
    val files: List<DriveFileDto> = emptyList(),
    val nextPageToken: String? = null
)

@Serializable
data class DriveFileDto(
    val id: String,
    val name: String = "",
    val mimeType: String? = null,
    val size: String? = null,
    val webViewLink: String? = null,
    val trashed: Boolean? = null,
    val parents: List<String>? = null
)

@Serializable
data class DriveCreateMetadataDto(
    val name: String,
    val mimeType: String? = null,
    val parents: List<String>? = null
)

@Serializable
data class DriveAboutResponseDto(
    val user: DriveUserDto? = null
)

@Serializable
data class DriveUserDto(
    val emailAddress: String? = null,
    val displayName: String? = null
)
