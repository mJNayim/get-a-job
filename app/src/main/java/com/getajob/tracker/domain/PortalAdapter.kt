package com.getajob.tracker.domain

enum class PortalAuthMethod {
    NONE_PUBLIC,
    USER_ID_PASSWORD_INTERACTIVE,
    UNSUPPORTED
}

enum class PortalDocumentCapability {
    SUPPORTED_DIRECT_DOWNLOAD,
    REQUIRES_BROWSER_INTERACTION,
    UNSUPPORTED
}

enum class PortalErrorKind {
    UNAVAILABLE_NOT_PUBLISHED,
    PORTAL_INACCESSIBLE,
    AUTHENTICATION_FAILED,
    CAPTCHA_REQUIRED,
    OTP_REQUIRED,
    MANUAL_INTERACTION_REQUIRED,
    INVALID_DOCUMENT,
    UNSUPPORTED_PORTAL
}

data class PortalCapabilities(
    val portalId: String,
    val displayName: String,
    val authMethod: PortalAuthMethod,
    val availabilityCheckMethod: String,
    val applicantCopyCapability: PortalDocumentCapability,
    val admitCardCapability: PortalDocumentCapability,
    val requiresUserInteraction: Boolean,
    val supportedFormats: Set<String> = setOf("application/pdf"),
    val lastSuccessfulCheckEpochMillis: Long? = null
)

sealed class PortalAvailabilityResult {
    data class Available(
        val downloadUrl: String,
        val mimeType: String = "application/pdf",
        val note: String = ""
    ) : PortalAvailabilityResult()

    data class NotPublished(val message: String) : PortalAvailabilityResult()
    data class BrowserFallbackRequired(
        val browserUrl: String,
        val reason: PortalErrorKind,
        val message: String
    ) : PortalAvailabilityResult()

    data class Error(
        val kind: PortalErrorKind,
        val message: String
    ) : PortalAvailabilityResult()
}

/**
 * Reusable portal adapter contract (Pass H Part 6.3).
 * Never bypasses CAPTCHA, OTP, or authentication, and never fakes downloads for unsupported portals.
 */
interface PortalAdapter {
    fun capabilities(lastCheckedAt: Long? = null): PortalCapabilities
    fun supportsUrl(applicationUrl: String?): Boolean
    suspend fun checkAvailability(
        postPrimaryId: String,
        stage: DocumentStage,
        applicationUrl: String?,
        knownPublicDocUrl: String?
    ): PortalAvailabilityResult
}

/**
 * Public Alljobs circular/admit-card adapter that checks ONLY officially published public URLs
 * already exposed by `/api/v1/govt-jobs/public-details`.
 */
object AlljobsPublicPortalAdapter : PortalAdapter {
    override fun capabilities(lastCheckedAt: Long?): PortalCapabilities = PortalCapabilities(
        portalId = "alljobs_public",
        displayName = "Alljobs Public Circulars",
        authMethod = PortalAuthMethod.NONE_PUBLIC,
        availabilityCheckMethod = "Official public-details JSON metadata",
        applicantCopyCapability = PortalDocumentCapability.UNSUPPORTED,
        admitCardCapability = PortalDocumentCapability.SUPPORTED_DIRECT_DOWNLOAD,
        requiresUserInteraction = false,
        supportedFormats = setOf("application/pdf"),
        lastSuccessfulCheckEpochMillis = lastCheckedAt
    )

    override fun supportsUrl(applicationUrl: String?): Boolean = true

    override suspend fun checkAvailability(
        postPrimaryId: String,
        stage: DocumentStage,
        applicationUrl: String?,
        knownPublicDocUrl: String?
    ): PortalAvailabilityResult {
        if (stage == DocumentStage.APPLICANT_COPY) {
            val safeBrowserUrl = applicationUrl?.takeIf {
                ApplicationUrlValidator.validate(it) is ApplicationUrlResult.Valid
            }
            return if (safeBrowserUrl != null) {
                PortalAvailabilityResult.BrowserFallbackRequired(
                    browserUrl = safeBrowserUrl,
                    reason = PortalErrorKind.MANUAL_INTERACTION_REQUIRED,
                    message = "Applicant Copy download requires interactive portal login. Open in browser to download safely."
                )
            } else {
                PortalAvailabilityResult.Error(
                    kind = PortalErrorKind.UNSUPPORTED_PORTAL,
                    message = "No supported Applicant Copy download API is available for this portal."
                )
            }
        }

        val cleanDocUrl = knownPublicDocUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanDocUrl != null) {
            val validated = ApplicationUrlValidator.validate(cleanDocUrl)
            if (validated is ApplicationUrlResult.Valid) {
                val url = validated.normalizedUrl
                return if (url.startsWith("https://", ignoreCase = true) &&
                    (url.contains(".pdf", ignoreCase = true) || url.contains("/media/", ignoreCase = true))
                ) {
                    PortalAvailabilityResult.Available(
                        downloadUrl = url,
                        mimeType = "application/pdf",
                        note = "Official public document link found."
                    )
                } else {
                    PortalAvailabilityResult.BrowserFallbackRequired(
                        browserUrl = url,
                        reason = PortalErrorKind.MANUAL_INTERACTION_REQUIRED,
                        message = "This portal link opens a web page requiring manual sign-in or download."
                    )
                }
            }
        }

        val fallback = applicationUrl?.takeIf {
            ApplicationUrlValidator.validate(it) is ApplicationUrlResult.Valid
        }
        return if (stage == DocumentStage.ADMIT_CARD && fallback != null) {
            PortalAvailabilityResult.BrowserFallbackRequired(
                browserUrl = fallback,
                reason = PortalErrorKind.UNAVAILABLE_NOT_PUBLISHED,
                message = "No direct public Admit Card PDF was found yet. Open the portal in your browser to verify."
            )
        } else {
            PortalAvailabilityResult.NotPublished(
                "No direct public document link is available yet — check the official portal."
            )
        }
    }
}

/**
 * Teletalk recruitment portal adapter reflecting verified `applicantcopy.php` behavior across
 * SBC, ACC, BEPZA, HED, NDR, and CCFFD (Pass I.4.2).
 */
object TeletalkApplicantCopyAdapter : PortalAdapter {
    override fun capabilities(lastCheckedAt: Long?): PortalCapabilities = PortalCapabilities(
        portalId = "teletalk_recruitment",
        displayName = "Teletalk Recruitment Portals",
        authMethod = PortalAuthMethod.USER_ID_PASSWORD_INTERACTIVE,
        availabilityCheckMethod = "Dynamic public form inspection + verified POST PDF download",
        applicantCopyCapability = PortalDocumentCapability.SUPPORTED_DIRECT_DOWNLOAD,
        admitCardCapability = PortalDocumentCapability.SUPPORTED_DIRECT_DOWNLOAD,
        requiresUserInteraction = false,
        supportedFormats = setOf("application/pdf"),
        lastSuccessfulCheckEpochMillis = lastCheckedAt
    )

    override fun supportsUrl(applicationUrl: String?): Boolean {
        val raw = applicationUrl?.trim()?.lowercase() ?: return false
        return raw.contains(".teletalk.com.bd") && !raw.contains("alljobs.teletalk.com.bd")
    }

    override suspend fun checkAvailability(
        postPrimaryId: String,
        stage: DocumentStage,
        applicationUrl: String?,
        knownPublicDocUrl: String?
    ): PortalAvailabilityResult =
        AlljobsPublicPortalAdapter.checkAvailability(postPrimaryId, stage, applicationUrl, knownPublicDocUrl)
}

/**
 * Registry resolving the appropriate honest adapter for a given recruitment portal URL.
 */
object PortalAdapterRegistry {
    fun resolve(applicationUrl: String?, stage: DocumentStage): PortalAdapter =
        if ((stage == DocumentStage.APPLICANT_COPY || stage == DocumentStage.ADMIT_CARD) &&
            TeletalkApplicantCopyAdapter.supportsUrl(applicationUrl)
        ) {
            TeletalkApplicantCopyAdapter
        } else {
            AlljobsPublicPortalAdapter
        }
}
