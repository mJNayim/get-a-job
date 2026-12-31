package com.getajob.tracker.data.remote

import com.getajob.tracker.worker.UploadContentValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.SequenceInputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

sealed class ApplicantCopyDownloadState {
    data class Downloaded(
        val file: File,
        val sizeBytes: Long,
        val portalHost: String,
        val sourceEndpoint: String
    ) : ApplicantCopyDownloadState()

    /**
     * Stage 2 HTML viewer ready for native offscreen WebView -> A4 PDF rendering when server-side
     * `download.php` is absent (e.g. HTTP 404 on `SBC2026`). Cookies remain ephemeral in memory only.
     */
    data class ViewerHtmlReady(
        val viewerUrl: String,
        val htmlContent: String,
        val portalHost: String,
        val sessionCookies: List<String> = emptyList()
    ) : ApplicantCopyDownloadState()

    data object CredentialsMissing : ApplicantCopyDownloadState()
    data class AmbiguousCredentials(val message: String) : ApplicantCopyDownloadState()
    data class LoginFailed(val message: String) : ApplicantCopyDownloadState()
    data class NotAvailable(val message: String) : ApplicantCopyDownloadState()
    data class PortalUnavailable(val message: String) : ApplicantCopyDownloadState()
    data class NetworkError(val message: String) : ApplicantCopyDownloadState()
    data class UnexpectedResponse(val message: String) : ApplicantCopyDownloadState()
    data class UserActionRequired(val browserUrl: String, val reason: String) : ApplicantCopyDownloadState()
    data class UnsupportedPortal(val browserUrl: String?, val message: String) : ApplicantCopyDownloadState()
    data class Failed(val message: String) : ApplicantCopyDownloadState()
}

enum class TeletalkPortalDocumentType(
    val entryScript: String,
    val fallbackEntryScripts: List<String> = emptyList(),
    val displayLabel: String
) {
    APPLICANT_COPY("applicantcopy.php", emptyList(), "Applicant Copy"),
    ADMIT_CARD("admitcard/", listOf("admitcard.php"), "Admit Card")
}

internal data class ParsedApplicantCopyForm(
    val actionUrl: String,
    val method: String,
    val userIdField: String,
    val passwordField: String,
    val submitFieldName: String?,
    val submitFieldValue: String,
    val hiddenInputs: Map<String, String>,
    val extraRequiredFields: List<String> = emptyList(),
    val allCredentialInputsDisabled: Boolean = false
)

/**
 * Teletalk Applicant Copy downloader with per-form action/field parsing, strict same-origin
 * redirect enforcement, binary PDF magic-byte sniffing, and honest error classification.
 *
 * Verified live public forms (zero CAPTCHA, zero OTP, zero hidden tokens; dummy POST returns
 * `Error! Invalid User!`):
 * - ACC:   `https://acc.teletalk.com.bd/acc_2026/applicantcopy.php`
 * - BEPZA: `https://bepza.teletalk.com.bd/bepza202611/applicantcopy.php`
 * - HED:   `https://hed.teletalk.com.bd/hed2026/applicantcopy.php`
 * - SBC:   `https://sbc.teletalk.com.bd/sbc2026/applicantcopy.php`
 * - NDR:   `https://ndr.teletalk.com.bd/applicantcopy.php`
 * - CCFFD: `https://ccffd.teletalk.com.bd/applicantcopy.php`
 *
 * Security invariants:
 * - Strictly HTTPS and `*.teletalk.com.bd` allowlist (unless overridden in unit tests).
 * - Rejects `alljobs.teletalk.com.bd` and cross-origin form actions / redirects.
 * - In-memory cookie jar discarded after each call (zero session persistence).
 * - Uppercases `user_id` matching Teletalk's `.textTransform` input constraint.
 * - Single login attempt only (never loops credentials to avoid account lockout).
 * - Never bypasses CAPTCHA, OTP, or MFA — pauses and returns [UserActionRequired].
 * - Never saves HTML masquerading as `.pdf`; validates `%PDF-` magic bytes + minimum plausible size.
 * - Never logs `user_id`, `password`, cookies, or raw HTML.
 */
class TeletalkApplicantCopyClient(
    private val baseHttpClient: OkHttpClient = defaultClient(),
    private val requireTeletalkHost: Boolean = true,
    private val endpointBaseOverride: String? = null,
    private val isCleartextPermittedForHost: (String) -> Boolean = ::defaultCleartextCheck
) {
    suspend fun downloadApplicantCopy(
        applicationUrl: String?,
        userId: String?,
        password: String?,
        destFile: File,
        preferredOrgHint: String? = null,
        preferredYearMonth: Int? = null
    ): ApplicantCopyDownloadState = downloadPortalDocument(
        applicationUrl = applicationUrl,
        userId = userId,
        password = password,
        destFile = destFile,
        preferredOrgHint = preferredOrgHint,
        preferredYearMonth = preferredYearMonth,
        docType = TeletalkPortalDocumentType.APPLICANT_COPY
    )

    /**
     * Dynamically inspects the live Teletalk Admit Card page (`admitcard/` or `admitcard.php`)
     * using the exact same 3-stage pipeline as Applicant Copy. Because Teletalk only exposes
     * Admit Card inputs after publication, unpublished pages return
     * [ApplicantCopyDownloadState.NotAvailable] without sending credentials, and published forms
     * with extra required fields (e.g. post selector, roll, DOB) or CAPTCHA/OTP pause cleanly
     * via [ApplicantCopyDownloadState.UserActionRequired].
     */
    suspend fun downloadAdmitCard(
        applicationUrl: String?,
        userId: String?,
        password: String?,
        destFile: File,
        preferredOrgHint: String? = null,
        preferredYearMonth: Int? = null
    ): ApplicantCopyDownloadState = downloadPortalDocument(
        applicationUrl = applicationUrl,
        userId = userId,
        password = password,
        destFile = destFile,
        preferredOrgHint = preferredOrgHint,
        preferredYearMonth = preferredYearMonth,
        docType = TeletalkPortalDocumentType.ADMIT_CARD
    )

    private suspend fun downloadPortalDocument(
        applicationUrl: String?,
        userId: String?,
        password: String?,
        destFile: File,
        preferredOrgHint: String?,
        preferredYearMonth: Int?,
        docType: TeletalkPortalDocumentType
    ): ApplicantCopyDownloadState = withContext(Dispatchers.IO) {
        val label = docType.displayLabel
        val entryScript = docType.entryScript
        if (userId.isNullOrBlank() || password.isNullOrBlank()) {
            return@withContext ApplicantCopyDownloadState.CredentialsMissing
        }
        val portalBase = endpointBaseOverride?.trimEnd('/') ?: normalizePortalBase(applicationUrl)
            ?: return@withContext ApplicantCopyDownloadState.UnsupportedPortal(
                browserUrl = applicationUrl,
                message = "Application portal URL is missing or unsupported."
            )

        var endpointUrl = "$portalBase/$entryScript"
        var activeBaseUrl = portalBase
        var downgradedHttpAllowed = false
        val scopedCookieJar = InMemoryCookieJar()
        val client = baseHttpClient.newBuilder()
            .cookieJar(scopedCookieJar)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()

        // 1. GET form page first (checks primary path e.g. `admitcard/`, then fallbacks like `admitcard.php`,
        //    then safe same-origin sub-portal discovery for multi-drive portals).
        val entryCandidates = listOf(entryScript) + docType.fallbackEntryScripts
        val formHtml: String = try {
            var resolvedHtml: String? = null
            var lastCode = 0

            for (entryPath in entryCandidates) {
                val candidateEndpoint = "$portalBase/$entryPath"
                val candidateHost = candidateEndpoint.toHttpUrlOrNull()?.host.orEmpty()
                val getReq = Request.Builder()
                    .url(candidateEndpoint)
                    .header("Accept", "text/html,application/xhtml+xml")
                    .header("User-Agent", DEFAULT_USER_AGENT)
                    .get()
                    .build()
                var followDowngradeUrl: String? = null
                try {
                    client.newCall(getReq).execute().use { resp ->
                        lastCode = resp.code
                        val finalUrl = resp.request.url
                        if (!isAllowedOrigin(finalUrl, portalBase, downgradedHttpAllowed)) {
                            return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                                "Portal redirected to an unexpected destination."
                            )
                        }
                        if (resp.code in HTTP_REDIRECT_CODES) {
                            val downgradeUrl = extractSameHostHttpDowngrade(resp.header("Location"), portalBase)
                            if (downgradeUrl != null) {
                                val downgradeHost = downgradeUrl.toHttpUrlOrNull()?.host.orEmpty()
                                if (downgradeHost.isNotEmpty() && isCleartextPermittedForHost(downgradeHost)) {
                                    followDowngradeUrl = downgradeUrl
                                } else {
                                    val hostPrefix = finalUrl.host.substringBefore('.').uppercase(Locale.ENGLISH)
                                    return@withContext ApplicantCopyDownloadState.UserActionRequired(
                                        browserUrl = downgradeUrl,
                                        reason = "$hostPrefix redirects HTTPS to unencrypted HTTP. For password safety, open in your browser to download."
                                    )
                                }
                            }
                        }
                        if (resp.isSuccessful) {
                            endpointUrl = finalUrl.toString()
                            activeBaseUrl = extractDirectoryBase(finalUrl) ?: portalBase
                            resolvedHtml = resp.body.string()
                        }
                    }
                } catch (sslEx: javax.net.ssl.SSLHandshakeException) {
                    if (candidateEndpoint.startsWith("https://", ignoreCase = true) &&
                        candidateHost.isNotEmpty() &&
                        isCleartextPermittedForHost(candidateHost)
                    ) {
                        logSafe("form_get_ssl_fallback_http", sslEx)
                        followDowngradeUrl = "http://${candidateEndpoint.substring(8)}"
                    } else {
                        throw sslEx
                    }
                }
                if (followDowngradeUrl != null) {
                    downgradedHttpAllowed = true
                    val httpReq = Request.Builder()
                        .url(followDowngradeUrl!!)
                        .header("Accept", "text/html,application/xhtml+xml")
                        .header("User-Agent", DEFAULT_USER_AGENT)
                        .get()
                        .build()
                    client.newCall(httpReq).execute().use { httpResp ->
                        lastCode = httpResp.code
                        val httpFinalUrl = httpResp.request.url
                        if (!isAllowedOrigin(httpFinalUrl, followDowngradeUrl!!, allowHttp = true)) {
                            return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                                "Portal redirected to an unexpected destination."
                            )
                        }
                        if (httpResp.isSuccessful) {
                            endpointUrl = httpFinalUrl.toString()
                            activeBaseUrl = extractDirectoryBase(httpFinalUrl) ?: activeBaseUrl
                            resolvedHtml = httpResp.body.string()
                        }
                    }
                }
                if (resolvedHtml != null || (lastCode != 404 && lastCode != 410)) break
            }

            if (resolvedHtml == null && (lastCode == 404 || lastCode == 410)) {
                val homeBase = if (downgradedHttpAllowed) activeBaseUrl else portalBase
                val homeHtml = runCatching {
                    client.newCall(
                        Request.Builder()
                            .url("$homeBase/")
                            .header("Accept", "text/html,application/xhtml+xml")
                            .header("User-Agent", DEFAULT_USER_AGENT)
                            .get()
                            .build()
                    ).execute().use { r -> if (r.isSuccessful) r.body.string() else null }
                }.getOrNull()

                if (!homeHtml.isNullOrBlank()) {
                    val discovered = discoverSubPortalPaths(
                        html = homeHtml,
                        preferredOrgHint = preferredOrgHint,
                        preferredYearMonth = preferredYearMonth,
                        portalHost = homeBase.toHttpUrlOrNull()?.host
                    )
                    for (sub in discovered.take(6)) {
                        val candidateBase = "$homeBase/$sub"
                        for (entryPath in entryCandidates) {
                            val candidateEndpoint = "$candidateBase/$entryPath"
                            val candidateHtml = runCatching {
                                client.newCall(
                                    Request.Builder()
                                        .url(candidateEndpoint)
                                        .header("Accept", "text/html,application/xhtml+xml")
                                        .header("User-Agent", DEFAULT_USER_AGENT)
                                        .get()
                                        .build()
                                ).execute().use { r -> if (r.isSuccessful) r.body.string() else null }
                            }.getOrNull()
                            if (!candidateHtml.isNullOrBlank() &&
                                (hasRecognizedCredentialForm(candidateHtml, candidateEndpoint) ||
                                    containsCaptchaOrOtp(candidateHtml) ||
                                    (docType == TeletalkPortalDocumentType.ADMIT_CARD && looksLikeNotPublishedNotice(candidateHtml)))
                            ) {
                                activeBaseUrl = candidateBase
                                endpointUrl = candidateEndpoint
                                resolvedHtml = candidateHtml
                                break
                            }
                        }
                        if (resolvedHtml != null) break
                    }
                }
            }

            val foundHtml = resolvedHtml
            if (foundHtml == null) {
                return@withContext when (lastCode) {
                    404, 410 -> ApplicantCopyDownloadState.NotAvailable(
                        if (docType == TeletalkPortalDocumentType.ADMIT_CARD) {
                            "Admit Card is not published yet on this portal."
                        } else {
                            "$label not available yet on this portal."
                        }
                    )
                    502, 503, 504 -> ApplicantCopyDownloadState.PortalUnavailable(
                        "Portal temporarily unavailable (HTTP $lastCode)."
                    )
                    else -> ApplicantCopyDownloadState.PortalUnavailable(
                        "Portal temporarily unavailable (HTTP $lastCode)."
                    )
                }
            }
            foundHtml
        } catch (e: SocketTimeoutException) {
            logSafe("form_get_timeout", e)
            return@withContext ApplicantCopyDownloadState.NetworkError(
                "Connection timed out while reaching the portal."
            )
        } catch (e: UnknownHostException) {
            logSafe("form_get_dns", e)
            return@withContext ApplicantCopyDownloadState.NetworkError(
                "Network connection problem. Check internet and try again."
            )
        } catch (e: java.net.UnknownServiceException) {
            logSafe("form_get_service", e)
            return@withContext ApplicantCopyDownloadState.NetworkError(
                "Portal rejected connection policy (${e.javaClass.simpleName})."
            )
        } catch (e: IOException) {
            logSafe("form_get_io", e)
            val cleartextFlag = if (e.message?.contains("CLEARTEXT", ignoreCase = true) == true) " cleartext-blocked" else ""
            return@withContext ApplicantCopyDownloadState.NetworkError(
                "Network connection problem while contacting the portal (${e.javaClass.simpleName}$cleartextFlag)."
            )
        } catch (e: Exception) {
            logSafe("form_get_err", e)
            return@withContext ApplicantCopyDownloadState.Failed(
                "Unable to contact the recruitment portal (${e.javaClass.simpleName})."
            )
        }

        if (containsCaptchaOrOtp(formHtml)) {
            return@withContext ApplicantCopyDownloadState.UserActionRequired(
                browserUrl = endpointUrl,
                reason = "CAPTCHA or OTP verification required. Continue in your browser."
            )
        }

        val parsedForm = parseApplicantCopyForm(formHtml, endpointUrl)
        if (parsedForm == null) {
            return@withContext if (docType == TeletalkPortalDocumentType.ADMIT_CARD &&
                looksLikeNotPublishedNotice(formHtml)
            ) {
                ApplicantCopyDownloadState.NotAvailable(
                    "Admit Card is not published yet on this portal."
                )
            } else if (docType == TeletalkPortalDocumentType.ADMIT_CARD) {
                ApplicantCopyDownloadState.NotAvailable(
                    "Admit Card form is not available yet on this portal."
                )
            } else {
                ApplicantCopyDownloadState.UnsupportedPortal(
                    browserUrl = portalBase,
                    message = "$label login form was not recognized on this portal. Open in browser."
                )
            }
        }

        if (parsedForm.allCredentialInputsDisabled) {
            return@withContext ApplicantCopyDownloadState.NotAvailable(
                if (docType == TeletalkPortalDocumentType.ADMIT_CARD) {
                    "Admit Card is not published yet on this portal."
                } else {
                    "$label form is currently disabled on this portal."
                }
            )
        }

        if (docType == TeletalkPortalDocumentType.ADMIT_CARD && parsedForm.extraRequiredFields.isNotEmpty()) {
            val fieldSummary = parsedForm.extraRequiredFields.take(3).joinToString(", ")
            return@withContext ApplicantCopyDownloadState.UserActionRequired(
                browserUrl = endpointUrl,
                reason = "Admit Card form requires additional fields ($fieldSummary). Open in your browser to download."
            )
        }

        // Reject cross-origin form actions strictly!
        val actionHttpUrl = parsedForm.actionUrl.toHttpUrlOrNull()
        if (actionHttpUrl == null || !isAllowedOrigin(actionHttpUrl, endpointUrl, downgradedHttpAllowed)) {
            return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                "Portal form points to an unexpected destination."
            )
        }

        // 2. Single legitimate POST matching the actual parsed form action, fields, and hidden inputs.
        val normalizedUserId = userId.trim().uppercase(Locale.ENGLISH)
        val formBodyBuilder = FormBody.Builder()
            .add(parsedForm.userIdField, normalizedUserId)
            .add(parsedForm.passwordField, password)
        if (!parsedForm.submitFieldName.isNullOrBlank()) {
            formBodyBuilder.add(parsedForm.submitFieldName, parsedForm.submitFieldValue)
        }
        parsedForm.hiddenInputs.forEach { (k, v) ->
            if (k != parsedForm.userIdField && k != parsedForm.passwordField && k != parsedForm.submitFieldName) {
                formBodyBuilder.add(k, v)
            }
        }

        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        try {
            val portPart = if (actionHttpUrl.port != 443 && actionHttpUrl.port != 80) ":${actionHttpUrl.port}" else ""
            val originHeader = "${actionHttpUrl.scheme}://${actionHttpUrl.host}$portPart"
            val postReq = Request.Builder()
                .url(parsedForm.actionUrl)
                .header("Referer", endpointUrl)
                .header("Origin", originHeader)
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("Accept", "application/pdf,text/html,*/*")
                .post(formBodyBuilder.build())
                .build()

            client.newCall(postReq).execute().use { resp ->
                if (!isAllowedOrigin(resp.request.url, endpointUrl, downgradedHttpAllowed)) {
                    return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                        "Portal redirected to an unexpected destination."
                    )
                }
                if (resp.code in listOf(502, 503, 504)) {
                    return@withContext ApplicantCopyDownloadState.PortalUnavailable(
                        "Portal temporarily unavailable (HTTP ${resp.code})."
                    )
                }
                if (resp.code == 404 || resp.code == 410) {
                    return@withContext ApplicantCopyDownloadState.NotAvailable(
                        "$label not available yet."
                    )
                }
                if (!resp.isSuccessful) {
                    return@withContext ApplicantCopyDownloadState.Failed(
                        "Portal returned HTTP ${resp.code} submitting login."
                    )
                }

                val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.ENGLISH)
                val contentDisposition = resp.header("Content-Disposition").orEmpty().lowercase(Locale.ENGLISH)
                val rawBytes = resp.body.bytes()
                if (rawBytes.isEmpty()) {
                    return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                        "Portal returned an empty response."
                    )
                }

                // Sniff actual bytes — catches PDFs served as `application/octet-stream` OR `Content-Disposition`!
                val startsWithPdfMagic = startsWithPdfMagicBytes(rawBytes)
                if (startsWithPdfMagic || contentType.contains("pdf") || contentDisposition.contains(".pdf")) {
                    if (!startsWithPdfMagic) {
                        return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                            "Unexpected portal response (expected PDF document)."
                        )
                    }
                    val size = saveAndValidatePdfBytes(rawBytes, partFile, destFile)
                        ?: return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                            "Downloaded PDF was empty or incomplete."
                        )
                    return@withContext ApplicantCopyDownloadState.Downloaded(
                        file = destFile,
                        sizeBytes = size,
                        portalHost = actionHttpUrl.host,
                        sourceEndpoint = parsedForm.actionUrl
                    )
                }

                val html = rawBytes.toString(Charsets.UTF_8)
                if (containsCaptchaOrOtp(html)) {
                    return@withContext ApplicantCopyDownloadState.UserActionRequired(
                        browserUrl = endpointUrl,
                        reason = "CAPTCHA or OTP verification required. Continue in your browser."
                    )
                }
                if (looksLikeInvalidLogin(html)) {
                    return@withContext ApplicantCopyDownloadState.LoginFailed(
                        "Invalid User ID or Password."
                    )
                }

                // Stage 2: Follow verified same-origin PDF / intermediate viewer redirect (`appcopy.php?data=...&info=...`).
                val downloadLink = extractPdfDownloadLink(html, activeBaseUrl, endpointUrl, downgradedHttpAllowed)
                if (downloadLink != null) {
                    val viewerReq = Request.Builder()
                        .url(downloadLink)
                        .header("Referer", parsedForm.actionUrl)
                        .header("User-Agent", DEFAULT_USER_AGENT)
                        .header("Accept", "application/pdf,text/html,*/*")
                        .get()
                        .build()
                    client.newCall(viewerReq).execute().use { viewerResp ->
                        val viewerFinalUrl = viewerResp.request.url
                        if (!isAllowedOrigin(viewerFinalUrl, endpointUrl, downgradedHttpAllowed)) {
                            return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                                "Portal PDF redirect pointed to an unexpected destination."
                            )
                        }
                        if (viewerResp.isSuccessful) {
                            val viewerBytes = viewerResp.body.bytes()
                            // Fast path: direct binary PDF from Stage 2 GET (preserves legacy portal compatibility).
                            if (startsWithPdfMagicBytes(viewerBytes)) {
                                val size = saveAndValidatePdfBytes(viewerBytes, partFile, destFile)
                                if (size != null) {
                                    return@withContext ApplicantCopyDownloadState.Downloaded(
                                        file = destFile,
                                        sizeBytes = size,
                                        portalHost = actionHttpUrl.host,
                                        sourceEndpoint = viewerFinalUrl.toString()
                                    )
                                }
                                return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                                    "Downloaded PDF was empty or incomplete."
                                )
                            }

                            // Stage 3: Intermediate HTML viewer page (e.g. `SBC2026/appcopy.php`)
                            // containing a same-origin `<form method="POST" action="download.php">`
                            // with hidden inputs (`domHtml`, `user_id`) and session cookie (`PHPSESSID`).
                            val viewerHtml = viewerBytes.toString(Charsets.UTF_8)
                            if (containsCaptchaOrOtp(viewerHtml)) {
                                return@withContext ApplicantCopyDownloadState.UserActionRequired(
                                    browserUrl = viewerFinalUrl.toString(),
                                    reason = "CAPTCHA or OTP verification required. Continue in your browser."
                                )
                            }
                            if (looksLikeInvalidLogin(viewerHtml)) {
                                return@withContext ApplicantCopyDownloadState.LoginFailed(
                                    "Invalid User ID or Password."
                                )
                            }
                            val viewerForm = parseViewerDownloadForm(viewerHtml, viewerFinalUrl.toString())
                            if (viewerForm != null) {
                                val dlActionUrl = viewerForm.actionUrl.toHttpUrlOrNull()
                                if (dlActionUrl == null || !isAllowedOrigin(dlActionUrl, endpointUrl, downgradedHttpAllowed)) {
                                    return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                                        "Viewer download form points to an unexpected destination."
                                    )
                                }
                                val dlBodyBuilder = FormBody.Builder()
                                viewerForm.fields.forEach { (k, v) -> dlBodyBuilder.add(k, v) }
                                val dlPort = if (dlActionUrl.port != 443 && dlActionUrl.port != 80) ":${dlActionUrl.port}" else ""
                                val dlOrigin = "${dlActionUrl.scheme}://${dlActionUrl.host}$dlPort"
                                val dlPostReq = Request.Builder()
                                    .url(viewerForm.actionUrl)
                                    .header("Referer", viewerFinalUrl.toString())
                                    .header("Origin", dlOrigin)
                                    .header("User-Agent", DEFAULT_USER_AGENT)
                                    .header("Accept", "application/pdf,application/octet-stream,*/*")
                                    .post(dlBodyBuilder.build())
                                    .build()
                                client.newCall(dlPostReq).execute().use { dlResp ->
                                    if (!isAllowedOrigin(dlResp.request.url, endpointUrl, downgradedHttpAllowed)) {
                                        return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                                            "Portal PDF download redirected to an unexpected destination."
                                        )
                                    }
                                    if (dlResp.code in listOf(502, 503, 504)) {
                                        return@withContext ApplicantCopyDownloadState.PortalUnavailable(
                                            "Portal temporarily unavailable (HTTP ${dlResp.code})."
                                        )
                                    }
                                    if (dlResp.isSuccessful) {
                                        val pdfBytes = dlResp.body.bytes()
                                        val size = saveAndValidatePdfBytes(pdfBytes, partFile, destFile)
                                        if (size != null) {
                                            return@withContext ApplicantCopyDownloadState.Downloaded(
                                                file = destFile,
                                                sizeBytes = size,
                                                portalHost = dlActionUrl.host,
                                                sourceEndpoint = viewerForm.actionUrl
                                            )
                                        }
                                    }
                                    // Fallback for portals like SBC2026 where server-side `download.php` returns HTTP 404/405/501
                                    // or non-PDF HTML while the viewer page already holds the complete HTML document!
                                    if (looksLikeRenderableApplicantCopyHtml(viewerHtml, docType)) {
                                        return@withContext ApplicantCopyDownloadState.ViewerHtmlReady(
                                            viewerUrl = viewerFinalUrl.toString(),
                                            htmlContent = viewerHtml,
                                            portalHost = dlActionUrl.host,
                                            sessionCookies = viewerResp.headers("Set-Cookie")
                                        )
                                    }
                                    if (dlResp.isSuccessful) {
                                        return@withContext ApplicantCopyDownloadState.UserActionRequired(
                                            browserUrl = endpointUrl,
                                            reason = "Portal did not return a direct PDF from the viewer download action. Open in browser to download."
                                        )
                                    }
                                    return@withContext ApplicantCopyDownloadState.Failed(
                                        "Portal returned HTTP ${dlResp.code} downloading $label PDF."
                                    )
                                }
                            }

                            if (looksLikeRenderableApplicantCopyHtml(viewerHtml, docType)) {
                                return@withContext ApplicantCopyDownloadState.ViewerHtmlReady(
                                    viewerUrl = viewerFinalUrl.toString(),
                                    htmlContent = viewerHtml,
                                    portalHost = actionHttpUrl.host,
                                    sessionCookies = viewerResp.headers("Set-Cookie")
                                )
                            }
                            return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                                "Unexpected portal response (download was not a valid PDF)."
                            )
                        }
                    }
                }

                val docKeyword = if (docType == TeletalkPortalDocumentType.ADMIT_CARD) "admit" else "applicant"
                if (html.contains(docKeyword, ignoreCase = true) &&
                    (html.contains("window.print", ignoreCase = true) || html.contains("print", ignoreCase = true))
                ) {
                    return@withContext ApplicantCopyDownloadState.UserActionRequired(
                        browserUrl = endpointUrl,
                        reason = "Portal returned a printable web $label rather than a direct PDF. Open in browser → Print → Save as PDF."
                    )
                }

                return@withContext ApplicantCopyDownloadState.UnexpectedResponse(
                    "Unexpected portal response. Open the portal in your browser to download."
                )
            }
        } catch (_: SocketTimeoutException) {
            partFile.delete()
            return@withContext ApplicantCopyDownloadState.NetworkError(
                "Connection timed out downloading $label."
            )
        } catch (_: UnknownHostException) {
            partFile.delete()
            return@withContext ApplicantCopyDownloadState.NetworkError(
                "Network connection problem. Check internet and try again."
            )
        } catch (_: IOException) {
            partFile.delete()
            return@withContext ApplicantCopyDownloadState.NetworkError(
                "Network connection problem during download."
            )
        } catch (_: Exception) {
            partFile.delete()
            return@withContext ApplicantCopyDownloadState.Failed(
                "$label download failed unexpectedly."
            )
        } finally {
            partFile.delete()
        }
    }

    /**
     * Resolves the true application portal for a selected job post.
     * NEVER substitutes `alljobs.teletalk.com.bd` or SMS footer links for the real portal.
     */
    fun resolvePortalUrlForJob(
        credentialSubdomain: String?,
        postApplicationUrl: String?
    ): String? {
        val postNormalized = normalizePortalBase(postApplicationUrl)
        val credCandidate = credentialSubdomain?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) raw
            else "https://$raw"
        }
        val credNormalized = normalizePortalBase(credCandidate)
        // Prefer the more specific same-host sub-portal path (e.g. `hed.teletalk.com.bd/hed2026`)
        // when the Alljobs listing only provides the bare root host (`hed.teletalk.com.bd`).
        if (postNormalized != null && credNormalized != null) {
            val postUrl = postNormalized.toHttpUrlOrNull()
            val credUrl = credNormalized.toHttpUrlOrNull()
            val postHasPath = postUrl?.pathSegments?.any { it.isNotBlank() } == true
            val credHasPath = credUrl?.pathSegments?.any { it.isNotBlank() } == true
            if (postUrl != null && credUrl != null &&
                postUrl.host.equals(credUrl.host, ignoreCase = true) &&
                !postHasPath && credHasPath
            ) {
                return credNormalized
            }
        }
        return postNormalized ?: credNormalized
    }

    internal fun parseApplicantCopyForm(html: String, pageUrl: String): ParsedApplicantCopyForm? {
        val forms = FORM_BLOCK_REGEX.findAll(html).toList()
        val chosen = forms.firstOrNull { m ->
            val lower = m.value.lowercase(Locale.ENGLISH)
            lower.contains("password") && lower.contains("user")
        } ?: forms.firstOrNull { m ->
            hasStandardApplicantCopyForm(m.value)
        } ?: return null

        val formTag = FORM_OPEN_TAG_REGEX.find(chosen.value)?.value ?: ""
        val rawAction = ATTR_ACTION_REGEX.find(formTag)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val actionUrl = if (rawAction.isEmpty()) {
            pageUrl
        } else {
            runCatching { URI(pageUrl).resolve(rawAction).toString() }.getOrNull() ?: return null
        }
        val method = ATTR_METHOD_REGEX.find(formTag)?.groupValues?.getOrNull(1)?.lowercase(Locale.ENGLISH) ?: "post"
        if (method != "post") return null

        val userField = findInputName(chosen.value, typeFilter = null, nameHint = "user")
            ?: if (chosen.value.lowercase(Locale.ENGLISH).contains("name=\"user_id\"")) "user_id" else return null
        val passField = findInputName(chosen.value, typeFilter = "password", nameHint = null)
            ?: if (chosen.value.lowercase(Locale.ENGLISH).contains("name=\"password\"")) "password" else return null

        val submitMatch = SUBMIT_BUTTON_REGEX.find(chosen.value) ?: SUBMIT_INPUT_REGEX.find(chosen.value)
        val submitName = submitMatch?.value?.let { ATTR_NAME_REGEX.find(it)?.groupValues?.getOrNull(1)?.trim() }
        val submitValue = submitMatch?.value?.let { ATTR_VALUE_REGEX.find(it)?.groupValues?.getOrNull(1) } ?: ""

        val userTag = findInputTag(chosen.value, userField)
        val passTag = findInputTag(chosen.value, passField)
        val allDisabled = (userTag != null && DISABLED_ATTR_REGEX.containsMatchIn(userTag)) &&
            (passTag != null && DISABLED_ATTR_REGEX.containsMatchIn(passTag))

        val extraFields = findExtraRequiredFields(
            formHtml = chosen.value,
            knownNames = setOfNotNull(userField, passField, submitName)
        )

        return ParsedApplicantCopyForm(
            actionUrl = actionUrl,
            method = method,
            userIdField = userField,
            passwordField = passField,
            submitFieldName = submitName,
            submitFieldValue = submitValue,
            hiddenInputs = extractHiddenInputs(chosen.value),
            extraRequiredFields = extraFields,
            allCredentialInputsDisabled = allDisabled
        )
    }

    private fun findInputTag(formHtml: String, fieldName: String): String? {
        return INPUT_TAG_REGEX.findAll(formHtml)
            .firstOrNull { m ->
                ATTR_NAME_REGEX.find(m.value)?.groupValues?.getOrNull(1)?.trim()
                    .equals(fieldName, ignoreCase = true)
            }?.value
    }

    private fun findExtraRequiredFields(formHtml: String, knownNames: Set<String>): List<String> {
        val knownLower = knownNames.map { it.lowercase(Locale.ENGLISH) }.toSet()
        val extras = mutableListOf<String>()
        INPUT_TAG_REGEX.findAll(formHtml).forEach { m ->
            val tag = m.value
            val type = ATTR_TYPE_REGEX.find(tag)?.groupValues?.getOrNull(1)?.lowercase(Locale.ENGLISH)
            if (type == "hidden" || type == "submit" || type == "button" || type == "reset" || type == "checkbox") {
                return@forEach
            }
            val name = ATTR_NAME_REGEX.find(tag)?.groupValues?.getOrNull(1)?.trim() ?: return@forEach
            if (name.lowercase(Locale.ENGLISH) !in knownLower) {
                extras.add(name)
            }
        }
        SELECT_TAG_REGEX.findAll(formHtml).forEach { m ->
            val name = ATTR_NAME_REGEX.find(m.value)?.groupValues?.getOrNull(1)?.trim() ?: return@forEach
            if (name.lowercase(Locale.ENGLISH) !in knownLower) {
                extras.add(name)
            }
        }
        return extras.distinct()
    }

    private fun findInputName(formHtml: String, typeFilter: String?, nameHint: String?): String? {
        INPUT_TAG_REGEX.findAll(formHtml).forEach { m ->
            val tag = m.value
            val type = ATTR_TYPE_REGEX.find(tag)?.groupValues?.getOrNull(1)?.lowercase(Locale.ENGLISH)
            if (type == "hidden" || type == "submit" || type == "button" || type == "reset") return@forEach
            val name = ATTR_NAME_REGEX.find(tag)?.groupValues?.getOrNull(1)?.trim() ?: return@forEach
            if (typeFilter != null && type != typeFilter) return@forEach
            if (nameHint != null && !name.lowercase(Locale.ENGLISH).contains(nameHint)) return@forEach
            return name
        }
        return null
    }

    internal data class ParsedViewerDownloadForm(
        val actionUrl: String,
        val fields: Map<String, String>
    )

    internal fun parseViewerDownloadForm(html: String, viewerPageUrl: String): ParsedViewerDownloadForm? {
        val forms = FORM_BLOCK_REGEX.findAll(html).toList()
        val chosen = forms.firstOrNull { m ->
            val formTag = FORM_OPEN_TAG_REGEX.find(m.value)?.value ?: ""
            val method = ATTR_METHOD_REGEX.find(formTag)?.groupValues?.getOrNull(1)?.lowercase(Locale.ENGLISH) ?: "get"
            val action = ATTR_ACTION_REGEX.find(formTag)?.groupValues?.getOrNull(1)?.lowercase(Locale.ENGLISH).orEmpty()
            val hasDownloadAction = action.contains("download") || action.contains("pdf") || action.contains("export")
            val hasDomHtml = m.value.contains("name=\"domHtml\"", ignoreCase = true) || m.value.contains("name='domHtml'", ignoreCase = true)
            method == "post" && (hasDownloadAction || hasDomHtml)
        } ?: return null

        val formTag = FORM_OPEN_TAG_REGEX.find(chosen.value)?.value ?: return null
        val rawAction = ATTR_ACTION_REGEX.find(formTag)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val actionUrl = if (rawAction.isEmpty()) viewerPageUrl else {
            runCatching { URI(viewerPageUrl).resolve(rawAction).toString() }.getOrNull() ?: return null
        }
        val fields = extractHiddenInputs(chosen.value)
        if (fields.isEmpty()) return null
        return ParsedViewerDownloadForm(actionUrl = actionUrl, fields = fields)
    }

    /**
     * Year-agnostic dynamic sub-portal discovery for multi-drive Teletalk portals
     * (e.g. `hed2026/`, `hed2027/`, `bepza202611/`, `bepza202701/`, `acc_2026/`, `bepza27/`).
     * Never hardcodes a calendar year; ranks by org hint, circular year-month match (when known),
     * full `YYYYMM` / `YYYY` / 2-digit year recency, and lexical order.
     */
    internal fun discoverSubPortalPaths(
        html: String,
        preferredOrgHint: String? = null,
        preferredYearMonth: Int? = null,
        portalHost: String? = null
    ): List<String> {
        val ignored = setOf(
            "css", "js", "img", "images", "docs", "assets", "fonts", "admitcard", "pdf",
            "help", "payment", "recover", "circulars", "applicantcopy", "admin", "api"
        )
        val hintSlug = preferredOrgHint
            ?.lowercase(Locale.ENGLISH)
            ?.replace(Regex("[^a-z0-9]"), "")
            ?.takeIf { it.length >= 2 }
        val targetYear = preferredYearMonth?.takeIf { it in 200001..209912 }?.div(100)
        val hostLower = portalHost?.lowercase(Locale.ENGLISH)

        val rawCandidates = mutableListOf<String>()
        SUB_PORTAL_ANY_HREF_REGEX.findAll(html).forEach { m ->
            val rawHref = m.groupValues[1].trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("mailto:", ignoreCase = true) ||
                rawHref.startsWith("javascript:", ignoreCase = true)
            ) return@forEach

            val normalizedPath = if (rawHref.startsWith("http://", ignoreCase = true) ||
                rawHref.startsWith("https://", ignoreCase = true)
            ) {
                val parsed = rawHref.toHttpUrlOrNull() ?: return@forEach
                if (hostLower != null && !parsed.host.equals(hostLower, ignoreCase = true)) return@forEach
                parsed.pathSegments.firstOrNull()?.trim('/').orEmpty()
            } else {
                rawHref
                    .removePrefix("./")
                    .removePrefix("/")
                    .substringBefore('?')
                    .substringBefore('#')
                    .trim('/')
            }
            if (normalizedPath.isBlank() || normalizedPath.contains('/') || normalizedPath.contains('.')) return@forEach
            if (normalizedPath.lowercase(Locale.ENGLISH) in ignored) return@forEach
            if (!normalizedPath.all { ch -> ch.isLetterOrDigit() || ch == '_' || ch == '-' }) return@forEach
            rawCandidates.add(normalizedPath)
        }

        return rawCandidates
            .distinct()
            .sortedWith(
                compareByDescending<String> { seg ->
                    val segClean = seg.lowercase(Locale.ENGLISH).replace(Regex("[^a-z0-9]"), "")
                    if (hintSlug != null && segClean.contains(hintSlug)) 2 else 0
                }.thenByDescending { seg ->
                    val ym = extractSubPortalYearMonth(seg)
                    when {
                        preferredYearMonth != null && ym == preferredYearMonth -> 3
                        targetYear != null && ym != null && ym / 100 == targetYear -> 2
                        preferredYearMonth != null && extractSubPortalYear(seg) == targetYear -> 2
                        else -> 0
                    }
                }.thenByDescending { seg ->
                    if (seg.any { it.isDigit() }) 1 else 0
                }.thenByDescending { seg ->
                    extractSubPortalYearMonth(seg) ?: ((extractSubPortalYear(seg) ?: 0) * 100)
                }.thenByDescending { it }
            )
            .toList()
    }

    private fun extractSubPortalYearMonth(segment: String): Int? {
        val m = YEAR_MONTH_REGEX.find(segment) ?: return null
        val ym = m.value.toIntOrNull() ?: return null
        val month = ym % 100
        return if (month in 1..12) ym else null
    }

    private fun extractSubPortalYear(segment: String): Int? {
        YEAR_REGEX.find(segment)?.value?.toIntOrNull()?.let { return it }
        val twoDigit = TWO_DIGIT_YEAR_SUFFIX_REGEX.find(segment)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return if (twoDigit != null && twoDigit in 20..99) 2000 + twoDigit else null
    }

    private fun extractSameHostHttpDowngrade(locationHeader: String?, expectedUrl: String): String? {
        val loc = locationHeader?.trim()?.takeIf { it.startsWith("http://", ignoreCase = true) } ?: return null
        val expected = expectedUrl.toHttpUrlOrNull() ?: return null
        val target = loc.toHttpUrlOrNull() ?: return null
        return if (target.host.equals(expected.host, ignoreCase = true)) loc else null
    }

    fun resolveApplicantCopyEndpoint(applicationUrl: String?): String? {
        val dir = normalizePortalBase(applicationUrl) ?: return null
        return "$dir/applicantcopy.php"
    }

    fun resolveAdmitCardEndpoint(applicationUrl: String?): String? {
        val dir = normalizePortalBase(applicationUrl) ?: return null
        return "$dir/admitcard/"
    }

    internal fun normalizePortalBase(applicationUrl: String?): String? {
        val raw = applicationUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val upgraded = if (raw.startsWith("http://", ignoreCase = true)) {
            "https://${raw.substring(7)}"
        } else raw
        val parsed = upgraded.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps) return null
        val host = parsed.host.lowercase(Locale.ENGLISH)
        if (requireTeletalkHost && !host.endsWith(".teletalk.com.bd")) return null
        if (host == "alljobs.teletalk.com.bd") return null

        val portPart = if (parsed.port != 443 && parsed.port != 80) ":${parsed.port}" else ""
        val cleanSegments = parsed.pathSegments.filter { it.isNotBlank() && it != "." && it != ".." }
        val dirSegments = if (cleanSegments.isNotEmpty() && cleanSegments.last().contains('.')) {
            cleanSegments.dropLast(1)
        } else {
            cleanSegments
        }
        val pathPart = if (dirSegments.isEmpty()) "" else "/${dirSegments.joinToString("/")}"
        return "${parsed.scheme}://${parsed.host}$portPart$pathPart"
    }

    private fun extractDirectoryBase(url: HttpUrl): String? {
        val portPart = if (url.port != 443 && url.port != 80) ":${url.port}" else ""
        val cleanSegments = url.pathSegments.filter { it.isNotBlank() && it != "." && it != ".." }
        val dirSegments = if (cleanSegments.isNotEmpty() && cleanSegments.last().contains('.')) {
            cleanSegments.dropLast(1)
        } else cleanSegments
        val pathPart = if (dirSegments.isEmpty()) "" else "/${dirSegments.joinToString("/")}"
        return "${url.scheme}://${url.host}$portPart$pathPart"
    }

    private fun isAllowedOrigin(
        candidate: HttpUrl,
        expectedOriginSource: String,
        allowHttp: Boolean = false
    ): Boolean {
        val expected = expectedOriginSource.toHttpUrlOrNull() ?: return false
        val sameHost = candidate.host.equals(expected.host, ignoreCase = true)
        val sameScheme = if (requireTeletalkHost) {
            candidate.isHttps || (allowHttp && !candidate.isHttps && isCleartextPermittedForHost(candidate.host))
        } else {
            candidate.scheme.equals(expected.scheme, ignoreCase = true)
        }
        val samePort = candidate.port == expected.port
        return sameHost && sameScheme && samePort
    }

    internal fun hasStandardApplicantCopyForm(html: String): Boolean {
        val lower = html.lowercase(Locale.ENGLISH)
        return lower.contains("name=\"user_id\"") && lower.contains("name=\"password\"")
    }

    internal fun hasRecognizedCredentialForm(html: String, pageUrl: String): Boolean {
        return hasStandardApplicantCopyForm(html) || parseApplicantCopyForm(html, pageUrl) != null
    }

    internal fun looksLikeNotPublishedNotice(html: String): Boolean {
        val lower = html.lowercase(Locale.ENGLISH)
        return lower.contains("not published") ||
            lower.contains("not yet published") ||
            lower.contains("will be published") ||
            lower.contains("will be available") ||
            lower.contains("coming soon") ||
            lower.contains("no admit card") ||
            lower.contains("admit card is not") ||
            lower.contains("has not been published") ||
            lower.contains("not available yet")
    }

    internal fun looksLikeRenderableApplicantCopyHtml(
        html: String,
        docType: TeletalkPortalDocumentType = TeletalkPortalDocumentType.APPLICANT_COPY
    ): Boolean {
        val lower = html.lowercase(Locale.ENGLISH)
        if (!lower.contains("<table")) return false
        val hasDocHint = if (docType == TeletalkPortalDocumentType.ADMIT_CARD) {
            lower.contains("admit") || lower.contains("roll") || lower.contains("exam")
        } else {
            lower.contains("applicant")
        }
        return hasDocHint || lower.contains("html2pdf") || lower.contains("jspdf") || lower.contains("window.print")
    }

    internal fun containsCaptchaOrOtp(html: String): Boolean {
        val lower = html.lowercase(Locale.ENGLISH)
        return lower.contains("g-recaptcha") ||
            lower.contains("hcaptcha") ||
            lower.contains("captcha") ||
            lower.contains("enter otp") ||
            lower.contains("verification code")
    }

    internal fun looksLikeInvalidLogin(html: String): Boolean {
        val lower = html.lowercase(Locale.ENGLISH)
        return lower.contains("error! invalid user") ||
            lower.contains("invalid user id") ||
            lower.contains("invalid user") ||
            lower.contains("wrong password") ||
            lower.contains("incorrect user") ||
            lower.contains("invalid password") ||
            lower.contains("user id or password") ||
            lower.contains("did not match")
    }

    internal fun extractHiddenInputs(html: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        HIDDEN_INPUT_REGEX.findAll(html).forEach { m ->
            val tag = m.value
            val name = ATTR_NAME_REGEX.find(tag)?.groupValues?.getOrNull(1)?.trim() ?: return@forEach
            val rawValue = ATTR_VALUE_DOUBLE_REGEX.find(tag)?.groupValues?.getOrNull(1)
                ?: ATTR_VALUE_SINGLE_REGEX.find(tag)?.groupValues?.getOrNull(1)
                ?: ""
            out[name] = unescapeHtmlAttr(rawValue)
        }
        return out
    }

    internal fun unescapeHtmlAttr(input: String): String {
        if (!input.contains('&')) return input
        var s = input
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#039;", "'")
            .replace("&#x27;", "'", ignoreCase = true)
            .replace("&apos;", "'")
        s = NUMERIC_HTML_ENTITY_REGEX.replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 1..0xFFFF) code.toChar().toString() else m.value
        }
        return s.replace("&amp;", "&")
    }

    internal fun extractPdfDownloadLink(
        html: String,
        portalBase: String,
        originCheckUrl: String = portalBase,
        allowHttp: Boolean = false
    ): String? {
        val candidate = PDF_HREF_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
            ?: META_REFRESH_ANY_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { looksLikeViewerOrDownloadTarget(it) }
            ?: EMBED_SRC_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { looksLikeViewerOrDownloadTarget(it) }
            ?: JS_REDIRECT_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { looksLikeViewerOrDownloadTarget(it) }
            ?: return null
        if (candidate.isEmpty()) return null
        return runCatching {
            val resolved = URI("$portalBase/").resolve(candidate).toString()
            val parsed = resolved.toHttpUrlOrNull() ?: return null
            if (!isAllowedOrigin(parsed, originCheckUrl, allowHttp)) return null
            resolved
        }.getOrNull()
    }

    private fun looksLikeViewerOrDownloadTarget(path: String): Boolean {
        val pathOnly = path.substringBefore('?').substringBefore('#').lowercase(Locale.ENGLISH)
        val fileName = pathOnly.substringAfterLast('/')
        if (fileName in IGNORED_NAV_PAGES) return false
        return pathOnly.endsWith(".pdf") ||
            pathOnly.endsWith(".php") ||
            pathOnly.contains("download") ||
            pathOnly.contains("viewpdf") ||
            pathOnly.contains("getpdf")
    }

    private fun startsWithPdfMagicBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 5 &&
            bytes[0] == '%'.code.toByte() &&
            bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'D'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[4] == '-'.code.toByte()
    }

    private fun saveAndValidatePdfBytes(
        bytes: ByteArray,
        partFile: File,
        destFile: File
    ): Long? {
        if (bytes.size < MIN_PLAUSIBLE_PDF_BYTES) return null
        if (!startsWithPdfMagicBytes(bytes)) return null
        return runCatching {
            partFile.parentFile?.mkdirs()
            val (mime, size) = UploadContentValidator.validateAndCopyStream(
                ByteArrayInputStream(bytes),
                partFile,
                imagesOnly = false
            )
            if (mime != "application/pdf" || size < MIN_PLAUSIBLE_PDF_BYTES) {
                partFile.delete()
                return null
            }
            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
            size
        }.getOrElse {
            partFile.delete()
            null
        }
    }

    private class InMemoryCookieJar : CookieJar {
        private val store = ConcurrentHashMap<String, List<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val host = url.host.lowercase(Locale.ENGLISH)
            val existing = store[host].orEmpty().associateBy { "${it.name}|${it.path}" }.toMutableMap()
            cookies.forEach { cookie ->
                existing["${cookie.name}|${cookie.path}"] = cookie
            }
            store[host] = existing.values.toList()
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val host = url.host.lowercase(Locale.ENGLISH)
            return store[host].orEmpty().filter { it.matches(url) }
        }
    }

    companion object {
        internal const val MIN_PLAUSIBLE_PDF_BYTES = 24
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private val FORM_BLOCK_REGEX = Regex("""<form\b[^>]*>.*?</form>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val FORM_OPEN_TAG_REGEX = Regex("""<form\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val INPUT_TAG_REGEX = Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val SELECT_TAG_REGEX = Regex("""<select\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val DISABLED_ATTR_REGEX = Regex("""\bdisabled(?:\s*=\s*["']?(?:disabled|true)?["']?)?(?=\s|/?>)""", RegexOption.IGNORE_CASE)
        private val SUBMIT_BUTTON_REGEX = Regex("""<button\b[^>]*type=["']submit["'][^>]*>""", RegexOption.IGNORE_CASE)
        private val SUBMIT_INPUT_REGEX = Regex("""<input\b[^>]*type=["']submit["'][^>]*>""", RegexOption.IGNORE_CASE)
        private val SUB_PORTAL_ANY_HREF_REGEX = Regex("""href=["']([^"']{2,100})["']""", RegexOption.IGNORE_CASE)
        private val YEAR_MONTH_REGEX = Regex("""20\d{2}(?:0[1-9]|1[0-2])""")
        private val TWO_DIGIT_YEAR_SUFFIX_REGEX = Regex("""[a-z_](\d{2})$""", RegexOption.IGNORE_CASE)
        private val PDF_HREF_REGEX = Regex("""href=["']([^"']*(?:\.pdf|download\.php|viewpdf\.php)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE)
        private val META_REFRESH_ANY_REGEX = Regex("""<meta[^>]*http-equiv=["']refresh["'][^>]*content=["']\d+\s*;\s*url=([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val EMBED_SRC_REGEX = Regex("""<(?:iframe|embed|object)\b[^>]*(?:src|data)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val JS_REDIRECT_REGEX = Regex("""(?:window\.location(?:\.href)?|location\.href)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val HIDDEN_INPUT_REGEX = Regex("""<input[^>]*type=["']hidden["'][^>]*>""", RegexOption.IGNORE_CASE)
        private val ATTR_ACTION_REGEX = Regex("""action=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
        private val ATTR_METHOD_REGEX = Regex("""method=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val ATTR_TYPE_REGEX = Regex("""type=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val ATTR_NAME_REGEX = Regex("""name=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val ATTR_VALUE_REGEX = Regex("""value=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
        private val ATTR_VALUE_DOUBLE_REGEX = Regex("""value="([^"]*)"""", RegexOption.IGNORE_CASE)
        private val ATTR_VALUE_SINGLE_REGEX = Regex("""value='([^']*)'""", RegexOption.IGNORE_CASE)
        private val NUMERIC_HTML_ENTITY_REGEX = Regex("""&#(\d+);""")
        private val YEAR_REGEX = Regex("""20\d{2}""")
        private val HTTP_REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val IGNORED_NAV_PAGES = setOf(
            "index.php", "payment.php", "recover.php", "help.php", "applicantcopy.php", "admitcard.php"
        )

        fun defaultCleartextCheck(host: String): Boolean {
            return runCatching {
                android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)
            }.getOrDefault(false)
        }

        fun logSafe(stage: String, error: Throwable) {
            val isCleartext = error.message?.contains("CLEARTEXT", ignoreCase = true) == true
            runCatching {
                android.util.Log.w(
                    "TeletalkPortalClient",
                    "stage=$stage ex=${error.javaClass.simpleName} cleartext=$isCleartext"
                )
            }
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectionSpecs(
                listOf(
                    ConnectionSpec.MODERN_TLS,
                    ConnectionSpec.COMPATIBLE_TLS,
                    ConnectionSpec.CLEARTEXT
                )
            )
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
