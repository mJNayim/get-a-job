package com.getajob.tracker.data.prefs

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build

data class NetworkSnapshot(
    val isConnected: Boolean,
    val isMetered: Boolean,
    val isDataSaverActive: Boolean
)

enum class NetworkTransferDecision {
    ALLOWED,
    NEEDS_CONFIRMATION,
    BLOCKED_UNMETERED_ONLY,
    BLOCKED_DATA_SAVER,
    OFFLINE
}

/**
 * Pure-JVM network policy helper enforcing independent mobile-data permissions for
 * document uploads and backups, respecting Android metered capabilities and Data Saver.
 *
 * Defaults:
 * - `allowUploadsOverMobileData = false`
 * - `allowBackupsOverMobileData = false`
 * Neither setting enables the other.
 */
object NetworkPolicyHelper {

    fun inspectCurrentNetwork(context: Context): NetworkSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkSnapshot(isConnected = false, isMetered = false, isDataSaverActive = false)
        val activeNetwork = cm.activeNetwork
            ?: return NetworkSnapshot(isConnected = false, isMetered = false, isDataSaverActive = false)
        val caps = cm.getNetworkCapabilities(activeNetwork)
            ?: return NetworkSnapshot(isConnected = false, isMetered = false, isDataSaverActive = false)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (!hasInternet) {
            return NetworkSnapshot(isConnected = false, isMetered = false, isDataSaverActive = false)
        }
        val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val dataSaverActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        } else {
            false
        }
        return NetworkSnapshot(
            isConnected = true,
            isMetered = !isUnmetered,
            isDataSaverActive = dataSaverActive
        )
    }

    fun evaluateUpload(
        network: NetworkSnapshot,
        allowUploadsOverMobileData: Boolean,
        isManualAction: Boolean,
        userConfirmedOnce: Boolean = false
    ): NetworkTransferDecision {
        if (!network.isConnected) return NetworkTransferDecision.OFFLINE
        if (!network.isMetered) return NetworkTransferDecision.ALLOWED
        if (userConfirmedOnce) return NetworkTransferDecision.ALLOWED
        if (!allowUploadsOverMobileData) return NetworkTransferDecision.BLOCKED_UNMETERED_ONLY
        if (network.isDataSaverActive && !isManualAction) return NetworkTransferDecision.BLOCKED_DATA_SAVER
        return if (isManualAction) NetworkTransferDecision.NEEDS_CONFIRMATION else NetworkTransferDecision.ALLOWED
    }

    fun evaluateBackup(
        network: NetworkSnapshot,
        allowBackupsOverMobileData: Boolean,
        isManualAction: Boolean,
        userConfirmedOnce: Boolean = false
    ): NetworkTransferDecision {
        if (!network.isConnected) return NetworkTransferDecision.OFFLINE
        if (!network.isMetered) return NetworkTransferDecision.ALLOWED
        if (userConfirmedOnce) return NetworkTransferDecision.ALLOWED
        if (!allowBackupsOverMobileData) {
            return if (isManualAction) {
                NetworkTransferDecision.BLOCKED_UNMETERED_ONLY
            } else {
                NetworkTransferDecision.BLOCKED_UNMETERED_ONLY
            }
        }
        if (network.isDataSaverActive && !isManualAction) return NetworkTransferDecision.BLOCKED_DATA_SAVER
        return if (isManualAction) NetworkTransferDecision.NEEDS_CONFIRMATION else NetworkTransferDecision.ALLOWED
    }

    /** Cloud restore over metered connections always requires explicit user confirmation. */
    fun evaluateCloudRestore(
        network: NetworkSnapshot,
        userConfirmedOnce: Boolean = false
    ): NetworkTransferDecision {
        if (!network.isConnected) return NetworkTransferDecision.OFFLINE
        if (!network.isMetered) return NetworkTransferDecision.ALLOWED
        return if (userConfirmedOnce) NetworkTransferDecision.ALLOWED else NetworkTransferDecision.NEEDS_CONFIRMATION
    }

    /** Local file restoration never triggers a mobile-data warning. */
    fun evaluateLocalRestore(): NetworkTransferDecision = NetworkTransferDecision.ALLOWED
}
