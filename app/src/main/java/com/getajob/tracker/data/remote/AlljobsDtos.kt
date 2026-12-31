package com.getajob.tracker.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ApiMessageDto(
    val en: String? = null,
    val bn: String? = null
)

@Serializable
data class PublishedJobsSearchResponseDto(
    val status: String? = null,
    val statusCode: Int? = null,
    val message: ApiMessageDto? = null,
    val totalPrivateJob: Int? = null,
    val count: Int = 0,
    val govtJobs: List<GovtJobListItemDto> = emptyList()
)

@Serializable
data class GovtJobListItemDto(
    @SerialName("job_primary_id") val jobPrimaryId: Long,
    @SerialName("job_title") val jobTitle: String,
    @SerialName("job_title_bn") val jobTitleBn: String? = null,
    @SerialName("job_id") val jobId: String? = null,
    @SerialName("job_type") val jobType: Int? = null,
    val vacancy: String? = null,
    @SerialName("vacancy_not_specific") val vacancyNotSpecific: Boolean = false,
    @SerialName("application_site_url") val applicationSiteUrl: String? = null,
    @SerialName("published_date") val publishedDate: String? = null,
    @SerialName("deadline_date") val deadlineDate: String? = null,
    val status: Int? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("organization_id") val organizationId: Long? = null,
    @SerialName("category_id") val categoryId: Int? = null,
    @SerialName("recruiter_id") val recruiterId: Int? = null,
    @SerialName("job_location") val jobLocation: String? = null,
    val salary: Int? = null,
    @SerialName("view_count") val viewCount: Int? = null,
    @SerialName("org_name") val orgName: String,
    @SerialName("org_name_bn") val orgNameBn: String? = null,
    @SerialName("short_name") val shortName: String? = null,
    val logo: String? = null,
    val website: String? = null,
    @SerialName("short_code") val shortCode: String? = null,
    @SerialName("industry_type_id") val industryTypeId: Long? = null,
    @SerialName("industry_title") val industryTitle: String? = null
)

@Serializable
data class PublicJobDetailsResponseDto(
    val status: String? = null,
    val statusCode: Int? = null,
    val message: ApiMessageDto? = null,
    val details: PublicJobDetailsDto? = null
)

@Serializable
data class PublicJobDetailsDto(
    val id: Long,
    @SerialName("job_title") val jobTitle: String,
    @SerialName("job_title_bn") val jobTitleBn: String? = null,
    @SerialName("job_id") val jobId: String? = null,
    @SerialName("job_type") val jobType: Int? = null,
    val vacancy: String? = null,
    val gender: Int? = null,
    @SerialName("min_age") val minAge: Int? = null,
    @SerialName("max_age") val maxAge: Int? = null,
    @SerialName("application_site") val applicationSite: String? = null,
    @SerialName("advertisement_file") val advertisementFile: String? = null,
    @SerialName("published_date") val publishedDate: String? = null,
    @SerialName("deadline_date") val deadlineDate: String? = null,
    @SerialName("advertisement_no") val advertisementNo: String? = null,
    @SerialName("advertisement_published_date") val advertisementPublishedDate: String? = null,
    @SerialName("admit_card") val admitCard: Boolean? = null,
    @SerialName("is_result") val isResult: Boolean? = null,
    @SerialName("is_notice") val isNotice: Boolean? = null,
    @SerialName("job_source") val jobSource: String? = null,
    @SerialName("admit_card_upload") val admitCardUpload: String? = null,
    @SerialName("download_url") val downloadUrl: String? = null,
    @SerialName("download_start_date") val downloadStartDate: String? = null,
    @SerialName("download_end_date") val downloadEndDate: String? = null,
    @SerialName("admit_card_text") val admitCardText: String? = null,
    @SerialName("result_upload") val resultUpload: String? = null,
    @SerialName("notice_upload") val noticeUpload: String? = null,
    @SerialName("notice_download_url") val noticeDownloadUrl: String? = null,
    @SerialName("notice_text") val noticeText: String? = null,
    @SerialName("vacancy_not_specific") val vacancyNotSpecific: Boolean = false,
    @SerialName("view_count") val viewCount: Int? = null,
    val status: Int? = null,
    @SerialName("job_utilities_govtorganization") val organization: PublicJobOrganizationDto? = null,
    @SerialName("package_wise_govt_jobs") val packages: List<PackageWiseGovtJobDto> = emptyList()
)

@Serializable
data class PublicJobOrganizationDto(
    val id: Long,
    val name: String,
    @SerialName("name_bn") val nameBn: String? = null,
    @SerialName("short_name") val shortName: String? = null,
    val logo: String? = null,
    val website: String? = null,
    val details: String? = null
)

@Serializable
data class PackageWiseGovtJobDto(
    val id: Long,
    @SerialName("job_id") val jobId: Long? = null,
    @SerialName("package_id") val packageId: Int? = null,
    @SerialName("start_date") val startDate: String? = null,
    @SerialName("end_date") val endDate: String? = null,
    @SerialName("govt_job_package") val govtJobPackage: GovtJobPackageDto? = null
)

@Serializable
data class GovtJobPackageDto(
    val name: String? = null,
    val description: String? = null
)
