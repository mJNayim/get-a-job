package com.getajob.tracker.ui.navigation

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.navigation3.runtime.NavKey
import com.getajob.tracker.R
import kotlinx.serialization.Serializable

sealed interface AppDestination : NavKey {
    @Serializable data object Home : AppDestination
    @Serializable data object Applications : AppDestination
    @Serializable data object Documents : AppDestination
    @Serializable data object More : AppDestination

    @Serializable data class JobDetail(val postPrimaryId: String) : AppDestination
    @Serializable data class PdfViewer(
        val title: String,
        val postPrimaryId: String? = null,
        val remoteUrl: String? = null,
        val driveFileId: String? = null,
        val localFilePath: String? = null,
        val isCircular: Boolean = false,
        val initialPage: Int? = null,
        val highlightRulePage: Int? = null
    ) : AppDestination
    @Serializable data object MyProfile : AppDestination
    @Serializable data object ScanHistory : AppDestination
    @Serializable data object ScanSettings : AppDestination
    @Serializable data object DriveAccount : AppDestination
    @Serializable data object AppearanceSettings : AppDestination
    @Serializable data object Updates : AppDestination
    @Serializable data object About : AppDestination
}

data class TopLevelTab(
    val destination: AppDestination,
    @param:StringRes val labelRes: Int,
    @param:DrawableRes val iconRes: Int
)

val topLevelTabs: List<TopLevelTab> = listOf(
    TopLevelTab(AppDestination.Home, R.string.nav_home, R.drawable.ic_nav_jobs),
    TopLevelTab(AppDestination.Applications, R.string.nav_applications, R.drawable.ic_nav_applications),
    TopLevelTab(AppDestination.Documents, R.string.nav_documents, R.drawable.ic_nav_documents),
    TopLevelTab(AppDestination.More, R.string.nav_more, R.drawable.ic_nav_more)
)

fun AppDestination.isTopLevel(): Boolean = when (this) {
    AppDestination.Home,
    AppDestination.Applications,
    AppDestination.Documents,
    AppDestination.More -> true
    else -> false
}
