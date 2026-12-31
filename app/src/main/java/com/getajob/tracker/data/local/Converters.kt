package com.getajob.tracker.data.local

import androidx.room.TypeConverter
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.UploadState

class Converters {

    @TypeConverter
    fun fromApplicationStatus(value: ApplicationStatus): String = value.name

    @TypeConverter
    fun toApplicationStatus(value: String): ApplicationStatus =
        runCatching { ApplicationStatus.valueOf(value) }.getOrDefault(ApplicationStatus.DISCOVERED)

    @TypeConverter
    fun fromDocumentStage(value: DocumentStage): String = value.name

    @TypeConverter
    fun toDocumentStage(value: String): DocumentStage =
        runCatching { DocumentStage.valueOf(value) }.getOrDefault(DocumentStage.OTHER)

    @TypeConverter
    fun fromUploadState(value: UploadState): String = value.name

    @TypeConverter
    fun toUploadState(value: String): UploadState =
        runCatching { UploadState.valueOf(value) }.getOrDefault(UploadState.FAILED)
}
