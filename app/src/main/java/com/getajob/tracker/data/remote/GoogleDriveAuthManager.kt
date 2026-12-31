package com.getajob.tracker.data.remote

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.getajob.tracker.data.prefs.SettingsRepository
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed class DriveAuthOutcome {
    data class Authorized(
        val accessToken: String,
        val accountEmail: String? = null,
        val displayName: String? = null,
        val verifiedByDriveApi: Boolean = false
    ) : DriveAuthOutcome()

    data class ResolutionRequired(val pendingIntent: PendingIntent) : DriveAuthOutcome()
    data class AccountPickerRequired(val pickerIntent: Intent) : DriveAuthOutcome()
    data class Failed(val message: String) : DriveAuthOutcome()
}

/**
 * Modern Play Services `AuthorizationClient` wrapper for the narrow `drive.file` scope with
 * **non-destructive account switching** and **server-verified account identity** (Pass I.4.2).
 *
 * Why no `CredentialManager.GetGoogleIdOption`:
 * No Google Cloud Web OAuth Client ID (`serverClientId`) exists in this repo (only the Android
 * package/SHA-1 OAuth client), so adding a placeholder Web Client ID would fail sign-in.
 * Instead, this manager pairs Google's official system account chooser (`AccountManager`) and
 * `AuthorizationClient` with `GET /drive/v3/about?fields=user(emailAddress,displayName)` —
 * officially permitted under `drive.file` — so the displayed email is verified against the
 * actual issued Drive access token.
 *
 * Safety invariants:
 * - Never silently selects or switches Google accounts.
 * - Never clears/overwrites an existing working Drive connection until a new account is BOTH
 *   authorized AND verified by Google Drive API (or the user explicitly taps Disconnect).
 * - Never logs OAuth access tokens.
 */
class GoogleDriveAuthManager(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val driveApiClient: GoogleDriveApiClient = GoogleDriveApiClient()
) {
    private val appContext = context.applicationContext
    private val authClient = Identity.getAuthorizationClient(appContext)

    @Volatile
    private var lastAccessToken: String? = null

    @Volatile
    private var pendingCandidateEmail: String? = null

    @Volatile
    private var interactiveAccountPickInProgress: Boolean = false

    @Volatile
    private var revokedBeforeAccountSwitch: Boolean = false

    fun createAccountPickerIntent(): Intent {
        return AccountManager.newChooseAccountIntent(
            /* selectedAccount = */ null,
            /* allowableAccounts = */ null,
            /* allowableAccountTypes = */ arrayOf(GOOGLE_ACCOUNT_TYPE),
            /* descriptionOverrideText = */ "Choose Google account for Get a Job backup",
            /* addAccountAuthTokenType = */ null,
            /* addAccountRequiredFeatures = */ null,
            /* addAccountOptions = */ null
        )
    }

    fun extractSelectedAccountEmail(data: Intent?): String? {
        return data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Requests Drive authorization for [explicitAccountEmail] (non-destructive when switching!).
     * Never writes [explicitAccountEmail] into persisted connected state until Google Drive
     * verifies the issued token via `about.get`.
     */
    suspend fun requestAuthorization(
        explicitAccountEmail: String? = null,
        promptAccountPickerIfMissing: Boolean = false,
        includeAppDataScope: Boolean = false
    ): DriveAuthOutcome {
        val cleanExplicit = explicitAccountEmail?.trim()?.takeIf { it.isNotEmpty() }
        val targetEmail = cleanExplicit
            ?: settingsRepository.getSettings().driveAccountEmail?.trim()?.takeIf { it.isNotEmpty() }

        if (targetEmail == null && promptAccountPickerIfMissing) {
            return DriveAuthOutcome.AccountPickerRequired(createAccountPickerIntent())
        }

        if (cleanExplicit != null) {
            pendingCandidateEmail = cleanExplicit
        }

        return try {
            val scopes = if (includeAppDataScope) {
                listOf(Scope(DRIVE_FILE_SCOPE), Scope(DRIVE_APPDATA_SCOPE))
            } else {
                listOf(Scope(DRIVE_FILE_SCOPE))
            }
            val builder = AuthorizationRequest.builder()
                .setRequestedScopes(scopes)
            if (targetEmail != null) {
                builder.setAccount(Account(targetEmail, GOOGLE_ACCOUNT_TYPE))
            }
            val result = authClient.authorize(builder.build()).awaitTask()
            if (result.hasResolution()) {
                val pi = result.pendingIntent
                if (pi != null) {
                    DriveAuthOutcome.ResolutionRequired(pi)
                } else {
                    pendingCandidateEmail = null
                    DriveAuthOutcome.Failed("Google authorization resolution unavailable")
                }
            } else {
                val token = result.accessToken
                val granted = result.grantedScopes
                if (includeAppDataScope && granted.isNotEmpty() && granted.none { it.contains("drive.appdata") }) {
                    pendingCandidateEmail = null
                    return DriveAuthOutcome.Failed("Please reconnect Google Drive to allow account-linked backups.")
                }
                if (!token.isNullOrBlank()) {
                    verifyAndCommitAuthorization(token, expectedEmail = targetEmail, isSwitch = cleanExplicit != null)
                } else {
                    pendingCandidateEmail = null
                    DriveAuthOutcome.Failed("Google Drive returned no access token")
                }
            }
        } catch (e: Exception) {
            pendingCandidateEmail = null
            DriveAuthOutcome.Failed(e.message ?: "Google Drive authorization failed")
        }
    }

    /**
     * Revokes ONLY this app's `drive.file` authorization grant (never removes Android system
     * Google accounts or affects other apps), matching Keepwise's `revokeDriveScope`.
     */
    suspend fun revokeDriveAccess(activityOrContext: Context, accountEmail: String?): Boolean {
        val tokenToClear = lastAccessToken
        lastAccessToken = null
        val client = Identity.getAuthorizationClient(activityOrContext)
        if (!tokenToClear.isNullOrBlank()) {
            runCatching {
                client.clearToken(ClearTokenRequest.builder().setToken(tokenToClear).build()).awaitTask()
            }
        }
        return runCatching {
            val builder = RevokeAccessRequest.builder()
                .setScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
            val cleanEmail = accountEmail?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanEmail != null) {
                builder.setAccount(Account(cleanEmail, GOOGLE_ACCOUNT_TYPE))
            }
            client.revokeAccess(builder.build()).awaitTask()
            true
        }.getOrDefault(false)
    }

    /**
     * Launches Google Play Services' unified `AuthorizationActivity` directly (`drive.file` scope
     * only, `Prompt.SELECT_ACCOUNT`, no `AccountManager` legacy chooser).
     *
     * For explicit **Change account**:
     * 1. First calls `authorize()` with `Prompt.SELECT_ACCOUNT` (non-destructive if Play Services
     *    presents the chooser directly — cancelling leaves the existing account untouched).
     * 2. If Play Services ignores `Prompt.SELECT_ACCOUNT` and silently returns a cached grant for
     *    the exact same account, revokes ONLY this app's `drive.file` grant for that account via
     *    `revokeAccess(...)` and re-invokes `authorize()` so the native chooser must appear.
     *    Tracks [revokedBeforeAccountSwitch] so cancellation honestly reports reconnect-needed
     *    instead of falsely claiming the revoked connection remained active.
     */
    suspend fun requestInteractiveAuthorization(
        activity: Activity,
        isExplicitAccountChange: Boolean = false
    ): DriveAuthOutcome {
        pendingCandidateEmail = null
        interactiveAccountPickInProgress = true
        revokedBeforeAccountSwitch = false
        val client = Identity.getAuthorizationClient(activity)
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
            .setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT)
            .build()
        return try {
            var result = client.authorize(request).awaitTask()
            if (!result.hasResolution() && isExplicitAccountChange) {
                val currentEmail = settingsRepository.getSettings().driveAccountEmail?.trim()
                val cachedToken = result.accessToken
                val cachedEmail = if (!cachedToken.isNullOrBlank()) {
                    runCatching { driveApiClient.getAccountIdentity(cachedToken).emailAddress?.trim() }.getOrNull()
                } else null
                if (!currentEmail.isNullOrBlank() && cachedEmail.equals(currentEmail, ignoreCase = true)) {
                    // Play Services returned the cached existing grant despite Prompt.SELECT_ACCOUNT.
                    // Revoke ONLY this app's drive.file grant, then re-invoke native authorization.
                    val revoked = revokeDriveAccess(activity, currentEmail)
                    if (!revoked) {
                        interactiveAccountPickInProgress = false
                        return DriveAuthOutcome.Failed(
                            "Could not reset the existing Google Drive authorization. Disconnect and reconnect to switch accounts."
                        )
                    }
                    revokedBeforeAccountSwitch = true
                    settingsRepository.setDriveAuthState(connected = false, needsReconnect = true, verified = false)
                    result = client.authorize(request).awaitTask()
                }
            }

            if (result.hasResolution()) {
                val pi = result.pendingIntent
                if (pi != null) {
                    DriveAuthOutcome.ResolutionRequired(pi)
                } else {
                    interactiveAccountPickInProgress = false
                    DriveAuthOutcome.Failed("Google authorization resolution unavailable")
                }
            } else {
                val granted = result.grantedScopes
                if (granted.isNotEmpty() && granted.none { it.contains(DRIVE_FILE_SCOPE) }) {
                    interactiveAccountPickInProgress = false
                    revokedBeforeAccountSwitch = false
                    return DriveAuthOutcome.Failed("Required Google Drive permission was not granted.")
                }
                val token = result.accessToken
                if (token.isNullOrBlank()) {
                    interactiveAccountPickInProgress = false
                    revokedBeforeAccountSwitch = false
                    return DriveAuthOutcome.Failed("Google Drive returned no access token")
                }
                if (isExplicitAccountChange) {
                    val currentEmail = settingsRepository.getSettings().driveAccountEmail?.trim()
                    val identityEmail = runCatching {
                        driveApiClient.getAccountIdentity(token).emailAddress?.trim()
                    }.getOrNull()
                    if (!currentEmail.isNullOrBlank() && identityEmail.equals(currentEmail, ignoreCase = true)) {
                        interactiveAccountPickInProgress = false
                        return DriveAuthOutcome.Failed(
                            if (revokedBeforeAccountSwitch) {
                                "Google Play Services reused the previous account. Reconnect when ready or add another account in Android Settings."
                            } else {
                                "No account chooser was displayed by Google Play Services."
                            }
                        )
                    }
                }
                interactiveAccountPickInProgress = false
                revokedBeforeAccountSwitch = false
                verifyAndCommitAuthorization(token, expectedEmail = null, isSwitch = true)
            }
        } catch (e: ApiException) {
            interactiveAccountPickInProgress = false
            if (e.statusCode == CommonStatusCodes.CANCELED) {
                DriveAuthOutcome.Failed(cancellationMessage())
            } else {
                revokedBeforeAccountSwitch = false
                DriveAuthOutcome.Failed(e.message ?: "Google Drive authorization failed")
            }
        } catch (e: Exception) {
            interactiveAccountPickInProgress = false
            revokedBeforeAccountSwitch = false
            DriveAuthOutcome.Failed(e.message ?: "Google Drive authorization failed")
        }
    }

    private fun cancellationMessage(): String {
        val wasRevoked = revokedBeforeAccountSwitch
        revokedBeforeAccountSwitch = false
        return if (wasRevoked) CANCELLED_AFTER_REVOKE_MESSAGE else CANCELLED_MESSAGE
    }

    suspend fun handleResolutionResult(
        data: Intent?,
        accountEmail: String? = null
    ): DriveAuthOutcome {
        val wasInteractivePick = interactiveAccountPickInProgress
        interactiveAccountPickInProgress = false
        val candidate = accountEmail?.trim()?.takeIf { it.isNotEmpty() } ?: pendingCandidateEmail
        if (data == null) {
            pendingCandidateEmail = null
            return DriveAuthOutcome.Failed(cancellationMessage())
        }
        val expectedEmail = if (wasInteractivePick) null else (candidate ?: settingsRepository.getSettings().driveAccountEmail)
        val isSwitch = wasInteractivePick || candidate != null
        return try {
            val result = authClient.getAuthorizationResultFromIntent(data)
            val granted = result.grantedScopes
            if (granted.isNotEmpty() && granted.none { it.contains(DRIVE_FILE_SCOPE) }) {
                pendingCandidateEmail = null
                revokedBeforeAccountSwitch = false
                return DriveAuthOutcome.Failed("Required Google Drive permission was not granted.")
            }
            val token = result.accessToken
            if (!token.isNullOrBlank()) {
                revokedBeforeAccountSwitch = false
                verifyAndCommitAuthorization(token, expectedEmail = expectedEmail, isSwitch = isSwitch)
            } else {
                pendingCandidateEmail = null
                revokedBeforeAccountSwitch = false
                DriveAuthOutcome.Failed("Authorization completed without access token")
            }
        } catch (e: ApiException) {
            pendingCandidateEmail = null
            if (e.statusCode == CommonStatusCodes.CANCELED) {
                DriveAuthOutcome.Failed(cancellationMessage())
            } else {
                revokedBeforeAccountSwitch = false
                DriveAuthOutcome.Failed(e.message ?: "Unable to read authorization result")
            }
        } catch (e: Exception) {
            pendingCandidateEmail = null
            revokedBeforeAccountSwitch = false
            DriveAuthOutcome.Failed(e.message ?: "Unable to read authorization result")
        }
    }

    private suspend fun verifyAndCommitAuthorization(
        token: String,
        expectedEmail: String?,
        isSwitch: Boolean
    ): DriveAuthOutcome {
        return try {
            val identity = driveApiClient.getAccountIdentity(token)
            val verifiedEmail = identity.emailAddress?.trim()?.takeIf { it.isNotEmpty() }
            if (verifiedEmail == null) {
                pendingCandidateEmail = null
                return DriveAuthOutcome.Failed("Google Drive could not verify the authorized account.")
            }
            if (expectedEmail != null && !verifiedEmail.equals(expectedEmail, ignoreCase = true)) {
                pendingCandidateEmail = null
                return DriveAuthOutcome.Failed(
                    "Authorized account did not match selected account ($verifiedEmail)."
                )
            }
            val currentSettings = settingsRepository.getSettings()
            val switchedToDifferentAccount = isSwitch &&
                !currentSettings.driveAccountEmail.isNullOrBlank() &&
                !currentSettings.driveAccountEmail.equals(verifiedEmail, ignoreCase = true)

            lastAccessToken = token
            pendingCandidateEmail = null
            if (switchedToDifferentAccount) {
                // Clear ALL account-specific folder IDs and backup metadata from the previous account
                // so the new account never reuses stale Drive folders, timestamps, or content hashes.
                settingsRepository.clearDriveBackupAccountMetadata()
            }
            settingsRepository.setDriveAuthState(
                connected = true,
                needsReconnect = false,
                accountEmail = verifiedEmail,
                displayName = identity.displayName?.trim()?.takeIf { it.isNotEmpty() },
                verified = true
            )
            DriveAuthOutcome.Authorized(
                accessToken = token,
                accountEmail = verifiedEmail,
                displayName = identity.displayName?.trim()?.takeIf { it.isNotEmpty() },
                verifiedByDriveApi = true
            )
        } catch (e: GoogleDriveException.AuthExpired) {
            pendingCandidateEmail = null
            DriveAuthOutcome.Failed("Authorization expired — please reconnect.")
        } catch (e: Exception) {
            // Do NOT replace an existing verified connection if Drive identity verification failed!
            pendingCandidateEmail = null
            DriveAuthOutcome.Failed(
                "Could not verify Google account with Drive (${e.javaClass.simpleName})."
            )
        }
    }

    suspend fun clearTokenAndMarkReconnect() {
        val tokenToClear = lastAccessToken
        lastAccessToken = null
        pendingCandidateEmail = null
        interactiveAccountPickInProgress = false
        if (!tokenToClear.isNullOrBlank()) {
            runCatching {
                val clearReq = ClearTokenRequest.builder().setToken(tokenToClear).build()
                authClient.clearToken(clearReq).awaitTask()
            }
        }
        settingsRepository.setDriveAuthState(connected = false, needsReconnect = true, verified = false)
    }

    suspend fun disconnect(activity: Activity? = null) {
        val currentEmail = settingsRepository.getSettings().driveAccountEmail
        pendingCandidateEmail = null
        interactiveAccountPickInProgress = false
        revokedBeforeAccountSwitch = false
        revokeDriveAccess(activity ?: appContext, currentEmail)
        settingsRepository.clearDriveState()
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { error ->
            if (cont.isActive) cont.resumeWithException(error)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }

    companion object {
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
        const val GOOGLE_ACCOUNT_TYPE = "com.google"
        const val CANCELLED_MESSAGE = "Authorization cancelled"
        const val CANCELLED_AFTER_REVOKE_MESSAGE = "Account change cancelled. Reconnect Google Drive to continue."
    }
}
