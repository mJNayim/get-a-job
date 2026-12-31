package com.getajob.tracker.ui.kit

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.getajob.tracker.R
import com.getajob.tracker.data.prefs.StructuredAddress
import com.getajob.tracker.data.prefs.WorkExperience
import com.getajob.tracker.domain.BangladeshLocations
import com.getajob.tracker.domain.EducationOptions
import com.getajob.tracker.domain.EducationQualification
import com.getajob.tracker.domain.ImageInspectionResult
import com.getajob.tracker.domain.PortalImageValidationStatus
import com.getajob.tracker.domain.ProfileFieldPolicy
import com.getajob.tracker.domain.ProfileFieldValidators
import com.getajob.tracker.domain.ProfileInputHelpers
import com.getajob.tracker.domain.ProfileSectionKey
import com.getajob.tracker.domain.QualificationLevel
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.ui.components.AppIconActionButton
import com.getajob.tracker.ui.components.AppPrimaryActionButton
import com.getajob.tracker.ui.theme.AppCard
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.util.ClipboardHelper
import com.getajob.tracker.ui.util.ExternalLinks
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyProfileScreen(
    viewModel: KitViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val pendingImageReview by viewModel.pendingImageReview.collectAsStateWithLifecycle()
    val pendingJpegSave by viewModel.pendingJpegSave.collectAsStateWithLifecycle()
    val busyPhoto by viewModel.busyPhotoAction.collectAsStateWithLifecycle()
    val busySignature by viewModel.busySignatureAction.collectAsStateWithLifecycle()
    val kit = state.kit
    val qualifications = remember(kit) {
        ProfileFieldPolicy.sortQualificationsChronologically(kit.resolvedQualifications())
    }
    val presentAddr = remember(kit) { kit.resolvedPresentAddress() }
    val permanentAddr = remember(kit) { kit.resolvedPermanentAddress() }

    val context = LocalContext.current
    val locationTree = remember(context) { BangladeshLocations.load(context) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Every section — including Personal Information — starts COLLAPSED on entry.
    var expandedSections by remember { mutableStateOf(emptySet<ProfileSectionKey>()) }

    var showPersonalDialog by remember { mutableStateOf(false) }
    var showContactDialog by remember { mutableStateOf(false) }
    var showAddressDialog by remember { mutableStateOf(false) }
    var showAddQualification by remember { mutableStateOf(false) }
    var editingQualification by remember { mutableStateOf<EducationQualification?>(null) }
    var deletingQualification by remember { mutableStateOf<Pair<EducationQualification, String>?>(null) }
    var showAddExperience by remember { mutableStateOf(false) }
    var editingExperience by remember { mutableStateOf<WorkExperience?>(null) }
    var deletingExperience by remember { mutableStateOf<WorkExperience?>(null) }
    var deletingSection by remember { mutableStateOf<ProfileSectionKey?>(null) }
    var deletingImageIsPhoto by remember { mutableStateOf<Boolean?>(null) }
    var pendingIsPhoto by remember { mutableStateOf(true) }

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) viewModel.stageKitImageForReview(context, pendingIsPhoto, uri)
    }

    val jpegSaver = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("image/jpeg")
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.completeSaveJpegToUri(context, uri)
        } else {
            viewModel.cancelSaveJpeg()
        }
    }

    LaunchedEffect(pendingJpegSave?.tempPath) {
        val pending = pendingJpegSave ?: return@LaunchedEffect
        jpegSaver.launch(pending.suggestedFileName)
    }

    val toggleSection: (ProfileSectionKey) -> Unit = { key ->
        expandedSections = ProfileFieldPolicy.toggleSection(expandedSections, key)
    }

    val statusMsg by viewModel.statusMessage.collectAsStateWithLifecycle()
    LaunchedEffect(statusMsg) {
        val msg = statusMsg ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearStatusMessage()
    }

    val copyField: (String, String, Boolean) -> Unit = { label, value, sensitive ->
        if (value.isNotBlank()) {
            ClipboardHelper.copy(context, label, value, sensitive = sensitive)
            scope.launch {
                snackbarHostState.showSnackbar(
                    if (sensitive) "$label copied (auto-clears in 60s)" else "$label copied"
                )
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.profile_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            // 1. Personal Information (collapsed by default; Copy button on every field)
            AppCard {
                val personalExpanded = ProfileSectionKey.PERSONAL in expandedSections
                val hasPersonal = kit.hasPersonalInfo()
                SectionHeaderRow(
                    title = ProfileSectionKey.PERSONAL.title,
                    expanded = personalExpanded,
                    onToggle = { toggleSection(ProfileSectionKey.PERSONAL) },
                    onEdit = { showPersonalDialog = true },
                    hasDataToDelete = hasPersonal,
                    onDelete = { deletingSection = ProfileSectionKey.PERSONAL }
                )
                AnimatedVisibility(visible = personalExpanded) {
                    Column {
                        CopyableFieldRow("Full Name", kit.fullName, false, copyField)
                        CopyableFieldRow("Full Name (Bangla)", kit.fullNameBn, false, copyField)
                        CopyableFieldRow("Father's Name", kit.fatherName, false, copyField)
                        CopyableFieldRow("Father's Name (Bangla)", kit.fatherNameBn, false, copyField)
                        CopyableFieldRow("Mother's Name", kit.motherName, false, copyField)
                        CopyableFieldRow("Mother's Name (Bangla)", kit.motherNameBn, false, copyField)
                        CopyableFieldRow("Date of Birth", ProfileInputHelpers.formatDisplayDate(kit.dateOfBirth), false, copyField)
                        CopyableFieldRow("Gender", kit.gender, false, copyField)
                        CopyableFieldRow("Religion", kit.religion, false, copyField)
                        CopyableFieldRow("Marital Status", kit.maritalStatus, false, copyField)
                        CopyableFieldRow("Nationality", kit.nationality, false, copyField)
                        CopyableFieldRow("Blood Group", kit.bloodGroup, false, copyField)
                        CopyableFieldRow("NID", kit.nid, true, copyField)
                        CopyableFieldRow("Birth Registration", kit.birthRegNo, true, copyField)
                        CopyableFieldRow("Passport No", kit.passportNo, true, copyField)
                        CopyableFieldRow("Passport Expiry", ProfileInputHelpers.formatDisplayDate(kit.passportExpiry), false, copyField)
                        CopyableFieldRow("Driving License", kit.drivingLicenseNo, true, copyField)
                        CopyableFieldRow("License Validity", ProfileInputHelpers.formatDisplayDate(kit.drivingLicenseExpiry), false, copyField)
                        if (!hasPersonal) {
                            EmptyHint("Tap Edit to add personal details.")
                        }
                    }
                }
            }

            // 2. Contact Information (collapsed by default; Copy button on every field)
            AppCard {
                val contactExpanded = ProfileSectionKey.CONTACT in expandedSections
                val hasContact = kit.hasContactInfo()
                SectionHeaderRow(
                    title = ProfileSectionKey.CONTACT.title,
                    expanded = contactExpanded,
                    onToggle = { toggleSection(ProfileSectionKey.CONTACT) },
                    onEdit = { showContactDialog = true },
                    hasDataToDelete = hasContact,
                    onDelete = { deletingSection = ProfileSectionKey.CONTACT }
                )
                AnimatedVisibility(visible = contactExpanded) {
                    Column {
                        CopyableFieldRow("Mobile Number", kit.mobile, false, copyField)
                        CopyableFieldRow("Email Address", kit.email, false, copyField)
                        if (!hasContact) {
                            EmptyHint("Tap Edit to add mobile and email.")
                        }
                    }
                }
            }

            // 3. Addresses (collapsed by default; individual Copy button on every address field)
            AppCard {
                val addressesExpanded = ProfileSectionKey.ADDRESSES in expandedSections
                val hasAddresses = kit.hasAddresses()
                SectionHeaderRow(
                    title = ProfileSectionKey.ADDRESSES.title,
                    expanded = addressesExpanded,
                    onToggle = { toggleSection(ProfileSectionKey.ADDRESSES) },
                    onEdit = { showAddressDialog = true },
                    hasDataToDelete = hasAddresses,
                    onDelete = { deletingSection = ProfileSectionKey.ADDRESSES }
                )
                AnimatedVisibility(visible = addressesExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        if (presentAddr.hasAnyContent()) {
                            AddressDetailsBlock(
                                heading = "Present Address",
                                addr = presentAddr,
                                onCopy = copyField
                            )
                        }
                        if (presentAddr.hasAnyContent() && permanentAddr.hasAnyContent()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        if (permanentAddr.hasAnyContent()) {
                            val permHeading = if (kit.sameAsPresentAddress) {
                                "Permanent Address (Same as present)"
                            } else {
                                "Permanent Address"
                            }
                            AddressDetailsBlock(
                                heading = permHeading,
                                addr = permanentAddr,
                                onCopy = copyField
                            )
                        }
                        if (!hasAddresses) {
                            EmptyHint("Tap Edit to add Division, District, Upazila & post code.")
                        }
                    }
                }
            }

            // 4. Educational Qualifications (collapsed by default; chronological level headings; per-record Edit/Delete only)
            AppCard {
                val eduExpanded = ProfileSectionKey.EDUCATION in expandedSections
                SectionHeaderRow(
                    title = ProfileSectionKey.EDUCATION.title,
                    expanded = eduExpanded,
                    onToggle = { toggleSection(ProfileSectionKey.EDUCATION) },
                    actionLabel = "Add",
                    onAction = { showAddQualification = true }
                )
                AnimatedVisibility(visible = eduExpanded) {
                    Column {
                        Spacer(Modifier.height(Spacing.xs))
                        if (qualifications.isEmpty()) {
                            EmptyHint("Add SSC, HSC, Diploma, Bachelor's, Master's, or other qualifications.")
                        } else {
                            qualifications.forEachIndexed { idx, qual ->
                                val legacyGpaInvalid = EducationOptions.usesScale(qual.resultType) &&
                                    qual.resultValue.isNotBlank() &&
                                    EducationResultValidator.validate(qual.resultValue, qual.scale) != null
                                val displayFields = remember(qual) {
                                    ProfileFieldPolicy.resolveQualificationDisplayFields(qual)
                                }
                                val heading = remember(qual, qualifications) {
                                    ProfileFieldPolicy.qualificationHeading(qual, qualifications)
                                }
                                val boardLabel = EducationOptions.institutionLabelFor(qual.level)
                                Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = heading,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            modifier = Modifier.weight(1f)
                                        )
                                        Row {
                                            IconButton(onClick = { editingQualification = qual }) {
                                                Icon(
                                                    painterResource(R.drawable.ic_edit),
                                                    contentDescription = "Edit $heading",
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                            IconButton(onClick = { deletingQualification = qual to heading }) {
                                                Icon(
                                                    painterResource(R.drawable.ic_delete),
                                                    contentDescription = "Delete $heading",
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                    CopyableFieldRow("Education Level", qual.level.label, false, copyField)
                                    CopyableFieldRow("Exam / Degree", qual.degreeName, false, copyField)
                                    CopyableFieldRow("Group / Subject", qual.subject, false, copyField)
                                    CopyableFieldRow(boardLabel, qual.boardOrUniversity, false, copyField)
                                    CopyableFieldRow("Institution", qual.institution, false, copyField)
                                    CopyableFieldRow("Course Duration", qual.durationYears, false, copyField)
                                    CopyableFieldRow("Passing Year", qual.passingYear, false, copyField)
                                    CopyableFieldRow("Roll", displayFields.roll, false, copyField)
                                    CopyableFieldRow("Registration Number", displayFields.registration, false, copyField)
                                    if (EducationOptions.usesScale(qual.resultType) && qual.resultValue.isNotBlank()) {
                                        val gpaDisplay = if (qual.scale.isNotBlank()) {
                                            "${qual.resultValue} / ${qual.scale}"
                                        } else {
                                            qual.resultValue
                                        }
                                        CopyableFieldRow(
                                            label = qual.resultType.label,
                                            value = gpaDisplay,
                                            sensitive = false,
                                            onCopy = copyField,
                                            copyValue = qual.resultValue.trim()
                                        )
                                    } else {
                                        val nonGpaResult = qual.divisionOrClass.ifBlank { qual.resultValue }
                                        CopyableFieldRow(qual.resultType.label, nonGpaResult, false, copyField)
                                    }
                                    CopyableFieldRow("Notes", displayFields.notes, false, copyField)
                                    if (legacyGpaInvalid) {
                                        Text(
                                            text = "Review GPA/scale value before reusing.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                                if (idx < qualifications.lastIndex) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                }
                            }
                        }
                    }
                }
            }

            // 5. Work Experience (collapsed by default; optional; section Delete + per-item Edit/Delete)
            AppCard {
                val expExpanded = ProfileSectionKey.EXPERIENCE in expandedSections
                val hasExperience = kit.workExperiences.isNotEmpty()
                SectionHeaderRow(
                    title = ProfileSectionKey.EXPERIENCE.title,
                    expanded = expExpanded,
                    onToggle = { toggleSection(ProfileSectionKey.EXPERIENCE) },
                    subtitle = "Optional — add if relevant to applications",
                    actionLabel = "Add",
                    onAction = { showAddExperience = true },
                    hasDataToDelete = hasExperience,
                    onDelete = { deletingSection = ProfileSectionKey.EXPERIENCE }
                )
                AnimatedVisibility(visible = expExpanded) {
                    Column {
                        if (!hasExperience) {
                            Spacer(Modifier.height(Spacing.xs))
                            EmptyHint("No work experience added yet.")
                        } else {
                            Spacer(Modifier.height(Spacing.xs))
                            kit.workExperiences.forEachIndexed { idx, exp ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = Spacing.xs),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            exp.designation.ifBlank { "Position" },
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                                        )
                                        Text(
                                            listOfNotNull(
                                                exp.organization.takeIf { it.isNotBlank() },
                                                exp.employmentType.takeIf { it.isNotBlank() }
                                            ).joinToString(" · "),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        exp.periodLabel().takeIf { it.isNotBlank() }?.let { p ->
                                            Text(p, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    Row {
                                        IconButton(onClick = { editingExperience = exp }) {
                                            Icon(painterResource(R.drawable.ic_edit), contentDescription = stringResource(R.string.action_edit), modifier = Modifier.size(18.dp))
                                        }
                                        IconButton(onClick = { deletingExperience = exp }) {
                                            Icon(
                                                painterResource(R.drawable.ic_delete),
                                                contentDescription = stringResource(R.string.action_delete),
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                                if (idx < kit.workExperiences.lastIndex) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                }
                            }
                        }
                    }
                }
            }

            // 6. Photo & Signature (collapsed by default; minimal icon-only controls)
            AppCard {
                val photoExpanded = ProfileSectionKey.PHOTO_SIGNATURE in expandedSections
                SectionHeaderRow(
                    title = ProfileSectionKey.PHOTO_SIGNATURE.title,
                    expanded = photoExpanded,
                    onToggle = { toggleSection(ProfileSectionKey.PHOTO_SIGNATURE) }
                )
                AnimatedVisibility(visible = photoExpanded) {
                    Column {
                        if (!state.canUploadToDrive) {
                            Text(
                                text = stringResource(R.string.profile_drive_required),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                            Spacer(Modifier.height(Spacing.xs))
                        }
                        val photoUploaded = !kit.photoDriveFileId.isNullOrBlank()
                        val photoOpenUrl = kit.photoWebViewLink?.takeIf { it.isNotBlank() }
                            ?: kit.photoDriveFileId?.takeIf { it.isNotBlank() }?.let { "https://drive.google.com/file/d/$it/view" }
                        ProfileImageRow(
                            title = "Photo",
                            requirementHint = "300×300 px · JPG/PNG · max 100 KB",
                            uploadState = kit.photoUploadState,
                            isUploaded = photoUploaded,
                            canUpload = state.canUploadToDrive,
                            isBusy = busyPhoto,
                            onOpen = { ExternalLinks.openUrl(context, photoOpenUrl) },
                            onUpload = {
                                pendingIsPhoto = true
                                imagePicker.launch(arrayOf("image/*"))
                            },
                            onDelete = { deletingImageIsPhoto = true },
                            onRetry = { viewModel.retryKitImage(context, isPhoto = true) },
                            onCancel = { viewModel.cancelPendingKitImage(isPhoto = true) }
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.xs + 2.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        val sigUploaded = !kit.signatureDriveFileId.isNullOrBlank()
                        val sigOpenUrl = kit.signatureWebViewLink?.takeIf { it.isNotBlank() }
                            ?: kit.signatureDriveFileId?.takeIf { it.isNotBlank() }?.let { "https://drive.google.com/file/d/$it/view" }
                        ProfileImageRow(
                            title = "Signature",
                            requirementHint = "300×80 px · JPG/PNG · max 50 KB",
                            uploadState = kit.signatureUploadState,
                            isUploaded = sigUploaded,
                            canUpload = state.canUploadToDrive,
                            isBusy = busySignature,
                            onOpen = { ExternalLinks.openUrl(context, sigOpenUrl) },
                            onUpload = {
                                pendingIsPhoto = false
                                imagePicker.launch(arrayOf("image/*"))
                            },
                            onDelete = { deletingImageIsPhoto = false },
                            onRetry = { viewModel.retryKitImage(context, isPhoto = false) },
                            onCancel = { viewModel.cancelPendingKitImage(isPhoto = false) }
                        )
                    }
                }
            }

            Spacer(Modifier.height(Spacing.xl))
        }
    }

    // --- Dialogs ---
    if (showPersonalDialog) {
        PersonalInfoDialog(
            kit = kit,
            onDismiss = { showPersonalDialog = false },
            onSave = {
                fullName, fullNameBn, father, fatherBn, mother, motherBn,
                dob, gender, religion, marital, nationality, blood,
                nid, birthReg, passport, passportExp, dl, dlExp ->
                showPersonalDialog = false
                viewModel.savePersonalInfo(
                    fullName = fullName, fullNameBn = fullNameBn,
                    fatherName = father, fatherNameBn = fatherBn,
                    motherName = mother, motherNameBn = motherBn,
                    dateOfBirth = dob, gender = gender, religion = religion,
                    maritalStatus = marital, nationality = nationality, bloodGroup = blood,
                    nid = nid, birthRegNo = birthReg,
                    passportNo = passport, passportExpiry = passportExp,
                    drivingLicenseNo = dl, drivingLicenseExpiry = dlExp
                )
            }
        )
    }

    if (showContactDialog) {
        ContactInfoDialog(
            mobileInitial = kit.mobile,
            emailInitial = kit.email,
            onDismiss = { showContactDialog = false },
            onSave = { m, e ->
                showContactDialog = false
                viewModel.saveContactInfo(m, e)
            }
        )
    }

    if (showAddressDialog) {
        StructuredAddressDialog(
            presentInitial = presentAddr,
            permanentInitial = if (kit.sameAsPresentAddress) StructuredAddress() else permanentAddr,
            sameInitial = kit.sameAsPresentAddress,
            locationTree = locationTree,
            onDismiss = { showAddressDialog = false },
            onSave = { p, perm, same ->
                showAddressDialog = false
                viewModel.saveStructuredAddresses(p, perm, same)
            }
        )
    }

    if (showAddQualification) {
        QualificationEditorDialog(
            initial = EducationQualification(level = QualificationLevel.HSC),
            onDismiss = { showAddQualification = false },
            onSave = { q ->
                showAddQualification = false
                viewModel.upsertQualification(q)
            }
        )
    }

    editingQualification?.let { qual ->
        QualificationEditorDialog(
            initial = qual,
            onDismiss = { editingQualification = null },
            onSave = { updated ->
                editingQualification = null
                viewModel.upsertQualification(updated)
            }
        )
    }

    deletingQualification?.let { (qual, heading) ->
        AlertDialog(
            onDismissRequest = { deletingQualification = null },
            title = { Text("Delete $heading?") },
            text = {
                Text(
                    "Remove \"$heading\" from Educational Qualifications? " +
                        "Other qualifications will remain unchanged."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteQualification(qual.id)
                    deletingQualification = null
                }) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingQualification = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    if (showAddExperience) {
        WorkExperienceEditorDialog(
            initial = WorkExperience(),
            onDismiss = { showAddExperience = false },
            onSave = { exp ->
                showAddExperience = false
                viewModel.upsertWorkExperience(exp)
            }
        )
    }

    editingExperience?.let { exp ->
        WorkExperienceEditorDialog(
            initial = exp,
            onDismiss = { editingExperience = null },
            onSave = { updated ->
                editingExperience = null
                viewModel.upsertWorkExperience(updated)
            }
        )
    }

    deletingExperience?.let { exp ->
        AlertDialog(
            onDismissRequest = { deletingExperience = null },
            title = { Text("Remove work experience?") },
            text = { Text("Remove \"${exp.designation.ifBlank { exp.organization }}\" from My Profile?") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteWorkExperience(exp.id)
                    deletingExperience = null
                }) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingExperience = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }

    deletingSection?.let { section ->
        AlertDialog(
            onDismissRequest = { deletingSection = null },
            title = { Text("Delete ${section.title}?") },
            text = {
                Text(
                    "This clears only ${section.title} data from My Profile. " +
                        "Other profile sections and Google Drive files will not be affected. " +
                        "Cancelling preserves your data."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    when (section) {
                        ProfileSectionKey.PERSONAL -> viewModel.clearPersonalInfo()
                        ProfileSectionKey.CONTACT -> viewModel.clearContactInfo()
                        ProfileSectionKey.ADDRESSES -> viewModel.clearAddresses()
                        ProfileSectionKey.EXPERIENCE -> viewModel.clearWorkExperiences()
                        else -> Unit
                    }
                    deletingSection = null
                }) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingSection = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    deletingImageIsPhoto?.let { isPhoto ->
        val label = if (isPhoto) "Photo" else "Signature"
        AlertDialog(
            onDismissRequest = { deletingImageIsPhoto = null },
            title = { Text("Delete $label?") },
            text = {
                Text(
                    "This removes only your $label from My Profile and Google Drive. " +
                        "Cancelling preserves your original $label."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deletingImageIsPhoto = null
                    viewModel.deleteKitImage(isPhoto)
                }) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingImageIsPhoto = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    pendingImageReview?.let { review ->
        KitImageValidationDialog(
            review = review,
            onResizeToJpeg = viewModel::resizeStagedImageToJpeg,
            onConfirmUpload = { viewModel.confirmUploadReviewedImage(context) },
            onDismiss = viewModel::cancelPendingImageReview
        )
    }
}

@Composable
private fun SectionHeaderRow(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    subtitle: String? = null,
    onEdit: (() -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    hasDataToDelete: Boolean = false,
    onDelete: (() -> Unit)? = null
) {
    val arrowRotation by animateFloatAsState(targetValue = if (expanded) 180f else 0f, label = "section_arrow")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                role = Role.Button
                stateDescription = if (expanded) "Expanded" else "Collapsed"
            }
            .clickable(onClick = onToggle)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium
            )
            if (expanded && !subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        // Collapsed headers render heading + expand/collapse affordance only.
        // Action controls are only composed while expanded, with Delete first and Edit/Add styled in primary green.
        if (expanded) {
            if (onDelete != null) {
                AppIconActionButton(
                    iconRes = R.drawable.ic_delete,
                    contentDescription = "Delete $title",
                    onClick = onDelete,
                    enabled = hasDataToDelete,
                    tint = MaterialTheme.colorScheme.error
                )
            }
            if (onEdit != null) {
                AppIconActionButton(
                    iconRes = R.drawable.ic_edit,
                    contentDescription = "Edit $title",
                    onClick = onEdit,
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            if (actionLabel != null && onAction != null) {
                AppPrimaryActionButton(
                    text = actionLabel,
                    onClick = onAction,
                    modifier = Modifier.padding(start = Spacing.xs, end = Spacing.xs)
                )
            }
        }
        Icon(
            painterResource(R.drawable.ic_expand_more),
            contentDescription = if (expanded) "Collapse $title" else "Expand $title",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(start = Spacing.xs)
                .size(20.dp)
                .rotate(arrowRotation)
        )
    }
}

@Composable
private fun AddressDetailsBlock(
    heading: String,
    addr: StructuredAddress,
    onCopy: (String, String, Boolean) -> Unit
) {
    Column {
        Text(
            text = heading,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface
        )
        CopyableFieldRow("Care Of", addr.careOf, false, onCopy)
        CopyableFieldRow("Village", addr.addressLine, false, onCopy)
        CopyableFieldRow("Post Office", addr.postOffice, false, onCopy)
        CopyableFieldRow("Post Code", addr.postCode, false, onCopy)
        CopyableFieldRow("Upazila / Thana", addr.upazila, false, onCopy)
        CopyableFieldRow("District", addr.district, false, onCopy)
        CopyableFieldRow("Division", addr.division, false, onCopy)
    }
}

@Composable
private fun EmptyHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun PersonalInfoDialog(
    kit: com.getajob.tracker.data.prefs.FormFillKit,
    onDismiss: () -> Unit,
    onSave: (
        fullName: String, fullNameBn: String,
        fatherName: String, fatherNameBn: String,
        motherName: String, motherNameBn: String,
        dateOfBirth: String, gender: String, religion: String,
        maritalStatus: String, nationality: String, bloodGroup: String,
        nid: String, birthRegNo: String,
        passportNo: String, passportExpiry: String,
        drivingLicenseNo: String, drivingLicenseExpiry: String
    ) -> Unit
) {
    var fullName by remember { mutableStateOf(kit.fullName) }
    var fullNameBn by remember { mutableStateOf(kit.fullNameBn) }
    var father by remember { mutableStateOf(kit.fatherName) }
    var fatherBn by remember { mutableStateOf(kit.fatherNameBn) }
    var mother by remember { mutableStateOf(kit.motherName) }
    var motherBn by remember { mutableStateOf(kit.motherNameBn) }
    var dob by remember { mutableStateOf(kit.dateOfBirth) }
    var gender by remember { mutableStateOf(kit.gender) }
    var religion by remember { mutableStateOf(kit.religion) }
    var marital by remember { mutableStateOf(kit.maritalStatus) }
    var nationality by remember { mutableStateOf(kit.nationality) }
    var blood by remember { mutableStateOf(kit.bloodGroup) }
    var nid by remember { mutableStateOf(kit.nid) }
    var birthReg by remember { mutableStateOf(kit.birthRegNo) }
    var passport by remember { mutableStateOf(kit.passportNo) }
    var passportExp by remember { mutableStateOf(kit.passportExpiry) }
    var dl by remember { mutableStateOf(kit.drivingLicenseNo) }
    var dlExp by remember { mutableStateOf(kit.drivingLicenseExpiry) }
    var dobError by remember { mutableStateOf<String?>(null) }
    var passportExpError by remember { mutableStateOf<String?>(null) }
    var dlExpError by remember { mutableStateOf<String?>(null) }
    val activeError = dobError ?: passportExpError ?: dlExpError

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Personal Information") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)) {
                activeError?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)
                ) {
                    OutlinedTextField(fullName, { fullName = it }, label = { Text("Full Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    BanglaOnlyTextField(fullNameBn, { fullNameBn = it }, label = "Full Name (Bangla, optional)")
                    OutlinedTextField(father, { father = it }, label = { Text("Father's Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    BanglaOnlyTextField(fatherBn, { fatherBn = it }, label = "Father's Name (Bangla, optional)")
                    OutlinedTextField(mother, { mother = it }, label = { Text("Mother's Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    BanglaOnlyTextField(motherBn, { motherBn = it }, label = "Mother's Name (Bangla, optional)")
                    ProfileDatePickerField(
                        label = "Date of Birth",
                        isoValue = dob,
                        error = dobError,
                        disallowFuture = true,
                        onDateSelected = { dob = it; dobError = ProfileInputHelpers.validateDateOfBirth(it) }
                    )
                    ChipSelectorRow("Gender", EducationOptions.GENDER_OPTIONS, gender) { gender = it }
                    SelectablePopupField(
                        label = "Religion (optional)",
                        selectedValue = religion,
                        options = EducationOptions.RELIGION_OPTIONS,
                        placeholder = "Select religion",
                        onClear = if (religion.isNotBlank()) ({ religion = "" }) else null,
                        onSelect = { religion = it }
                    )
                    ChipSelectorRow("Marital Status", EducationOptions.MARITAL_STATUS_OPTIONS, marital) { marital = it }
                    OutlinedTextField(nationality, { nationality = it }, label = { Text("Nationality (e.g., Bangladeshi)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    SelectablePopupField(
                        label = "Blood Group (optional)",
                        selectedValue = blood,
                        options = EducationOptions.BLOOD_GROUP_OPTIONS,
                        placeholder = "Select blood group",
                        onClear = if (blood.isNotBlank()) ({ blood = "" }) else null,
                        onSelect = { blood = it }
                    )
                    OutlinedTextField(nid, { nid = it }, label = { Text("NID") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(birthReg, { birthReg = it }, label = { Text("Birth Registration No") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(passport, { passport = it }, label = { Text("Passport No (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    ProfileDatePickerField(
                        label = "Passport Expiry",
                        isoValue = passportExp,
                        error = passportExpError,
                        disallowFuture = false,
                        onDateSelected = { passportExp = it; passportExpError = ProfileInputHelpers.validateExpiryDate(it, "Passport expiry") }
                    )
                    OutlinedTextField(dl, { dl = it }, label = { Text("Driving License No (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    ProfileDatePickerField(
                        label = "License Validity",
                        isoValue = dlExp,
                        error = dlExpError,
                        disallowFuture = false,
                        onDateSelected = { dlExp = it; dlExpError = ProfileInputHelpers.validateExpiryDate(it, "License validity") }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                dobError = ProfileInputHelpers.validateDateOfBirth(dob)
                passportExpError = ProfileInputHelpers.validateExpiryDate(passportExp, "Passport expiry")
                dlExpError = ProfileInputHelpers.validateExpiryDate(dlExp, "License validity")
                if (dobError != null || passportExpError != null || dlExpError != null) {
                    return@TextButton
                }
                onSave(
                    fullName, fullNameBn, father, fatherBn, mother, motherBn,
                    dob, gender, religion, marital, nationality, blood,
                    nid, birthReg, passport, passportExp, dl, dlExp
                )
            }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

@Composable
private fun ContactInfoDialog(
    mobileInitial: String,
    emailInitial: String,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var mobile by remember { mutableStateOf(mobileInitial) }
    var email by remember { mutableStateOf(emailInitial) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Contact Information") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedTextField(
                    value = mobile,
                    onValueChange = { mobile = it.filter { ch -> ch.isDigit() }.take(11); errorMsg = null },
                    label = { Text("Mobile Number (11 digits)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it; errorMsg = null },
                    label = { Text("Email Address") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                errorMsg?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val err = ProfileFieldValidators.validateMobile(mobile)
                    ?: ProfileFieldValidators.validateEmail(email)
                if (err != null) {
                    errorMsg = err
                    return@TextButton
                }
                onSave(mobile, email)
            }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

@Composable
private fun StructuredAddressDialog(
    presentInitial: StructuredAddress,
    permanentInitial: StructuredAddress,
    sameInitial: Boolean,
    locationTree: Map<String, Map<String, List<String>>>,
    onDismiss: () -> Unit,
    onSave: (present: StructuredAddress, permanent: StructuredAddress, sameAsPresent: Boolean) -> Unit
) {
    var present by remember { mutableStateOf(presentInitial) }
    var permanent by remember { mutableStateOf(permanentInitial) }
    var same by remember { mutableStateOf(sameInitial) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Addresses") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text("Present Address", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                AddressBlockEditor(present, locationTree) { present = it }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { same = !same }
                ) {
                    Checkbox(checked = same, onCheckedChange = { same = it })
                    Text("Permanent address same as present", style = MaterialTheme.typography.bodyMedium)
                }

                if (!same) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("Permanent Address", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                    AddressBlockEditor(permanent, locationTree) { permanent = it }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(present, permanent, same) }) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

@Composable
private fun AddressBlockEditor(
    addr: StructuredAddress,
    locationTree: Map<String, Map<String, List<String>>>,
    onChange: (StructuredAddress) -> Unit
) {
    val divisions = remember(locationTree) { BangladeshLocations.divisions(locationTree) }
    val districts = remember(locationTree, addr.division) { BangladeshLocations.districtsOf(locationTree, addr.division) }
    val upazilas = remember(locationTree, addr.division, addr.district) {
        BangladeshLocations.upazilasOf(locationTree, addr.division, addr.district)
    }

    var pickType by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)) {
        OutlinedTextField(addr.careOf, { onChange(addr.copy(careOf = it)) }, label = { Text("Care Of (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        SelectorFieldButton("Division", addr.division) { pickType = "DIV" }
        SelectorFieldButton("District", addr.district, enabled = addr.division.isNotBlank() || districts.isNotEmpty()) { pickType = "DIST" }
        SelectorFieldButton("Upazila / Thana", addr.upazila, enabled = addr.district.isNotBlank() || upazilas.isNotEmpty()) { pickType = "UPA" }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            OutlinedTextField(addr.postOffice, { onChange(addr.copy(postOffice = it)) }, label = { Text("Post Office") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(
                value = addr.postCode,
                onValueChange = { onChange(addr.copy(postCode = it.filter { ch -> ch.isDigit() }.take(6))) },
                label = { Text("Post Code") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.weight(0.75f)
            )
        }
        OutlinedTextField(
            value = addr.addressLine,
            onValueChange = { onChange(addr.copy(addressLine = it)) },
            label = { Text("Village / House / Road") },
            modifier = Modifier.fillMaxWidth()
        )
    }

    pickType?.let { pt ->
        val (title, opts) = when (pt) {
            "DIV" -> "Select Division" to divisions
            "DIST" -> "Select District" to districts
            else -> "Select Upazila / Thana" to upazilas
        }
        SearchableOptionDialog(
            title = title,
            options = opts,
            allowCustom = pt == "UPA",
            onDismiss = { pickType = null },
            onSelect = { chosen ->
                pickType = null
                when (pt) {
                    "DIV" -> {
                        val next = if (chosen.equals(addr.division, ignoreCase = true)) addr
                        else addr.copy(division = chosen, district = "", upazila = "")
                        onChange(next)
                    }
                    "DIST" -> {
                        val next = if (chosen.equals(addr.district, ignoreCase = true)) addr
                        else addr.copy(district = chosen, upazila = "")
                        onChange(next)
                    }
                    else -> onChange(addr.copy(upazila = chosen))
                }
            }
        )
    }
}

@Composable
private fun SelectorFieldButton(label: String, value: String, enabled: Boolean = true, onClick: () -> Unit) {
    val semanticLabel = if (value.isBlank()) label else "$label: $value"
    val fieldColors = if (enabled) {
        OutlinedTextFieldDefaults.colors(
            disabledTextColor = MaterialTheme.colorScheme.onSurface,
            disabledBorderColor = MaterialTheme.colorScheme.outline,
            disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            disabledTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        OutlinedTextFieldDefaults.colors()
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                role = Role.Button
                contentDescription = semanticLabel
                if (!enabled) disabled()
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClickLabel = "Select $label",
                onClick = onClick
            )
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            enabled = false,
            label = { Text(label) },
            trailingIcon = {
                Icon(
                    painterResource(R.drawable.ic_search),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            },
            colors = fieldColors,
            modifier = Modifier
                .fillMaxWidth()
                .clearAndSetSemantics {}
        )
    }
}

@Composable
private fun SearchableOptionDialog(
    title: String,
    options: List<String>,
    allowCustom: Boolean = false,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(options, query) { BangladeshLocations.filterOptions(options, query) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                    items(filtered) { item ->
                        Text(
                            text = item,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(item) }
                                .padding(vertical = 10.dp, horizontal = 4.dp)
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    if (allowCustom && query.isNotBlank() && filtered.none { it.equals(query.trim(), ignoreCase = true) }) {
                        item {
                            Text(
                                text = "Use \"${query.trim()}\"",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelect(query.trim()) }
                                    .padding(vertical = 10.dp, horizontal = 4.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

@Composable
private fun ChipSelectorRow(label: String, options: List<String>, selected: String, onSelect: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            options.forEach { opt ->
                FilterChip(
                    selected = selected.equals(opt, ignoreCase = true),
                    onClick = { onSelect(if (selected.equals(opt, ignoreCase = true)) "" else opt) },
                    label = { Text(opt, maxLines = 1) }
                )
            }
        }
    }
}

@Composable
private fun WorkExperienceEditorDialog(
    initial: WorkExperience,
    onDismiss: () -> Unit,
    onSave: (WorkExperience) -> Unit
) {
    var org by remember { mutableStateOf(initial.organization) }
    var desig by remember { mutableStateOf(initial.designation) }
    var empType by remember { mutableStateOf(initial.employmentType) }
    var start by remember { mutableStateOf(initial.startDate) }
    var end by remember { mutableStateOf(initial.endDate) }
    var current by remember { mutableStateOf(initial.currentlyWorking) }
    var resp by remember { mutableStateOf(initial.responsibilities) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.organization.isBlank() && initial.designation.isBlank()) "Add Experience" else "Edit Experience") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)
            ) {
                OutlinedTextField(org, { org = it }, label = { Text("Organization") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(desig, { desig = it }, label = { Text("Designation") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                ChipSelectorRow("Employment Type (optional)", EducationOptions.EMPLOYMENT_TYPE_OPTIONS, empType) { empType = it }
                ProfileDatePickerField(
                    label = "Start Date",
                    isoValue = start,
                    error = null,
                    disallowFuture = true,
                    onDateSelected = { start = it; errorMsg = null }
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { current = !current }
                ) {
                    Checkbox(checked = current, onCheckedChange = { current = it; if (it) end = "" })
                    Text("Currently working here", style = MaterialTheme.typography.bodyMedium)
                }
                if (!current) {
                    ProfileDatePickerField(
                        label = "End Date",
                        isoValue = end,
                        error = null,
                        disallowFuture = false,
                        onDateSelected = { end = it; errorMsg = null }
                    )
                }
                OutlinedTextField(resp, { resp = it }, label = { Text("Responsibilities (optional)") }, modifier = Modifier.fillMaxWidth())
                errorMsg?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val err = ProfileFieldValidators.validateExperienceDates(start, end, current)
                if (err != null) {
                    errorMsg = err
                    return@TextButton
                }
                onSave(
                    initial.copy(
                        organization = org.trim(),
                        designation = desig.trim(),
                        employmentType = empType.trim(),
                        startDate = start.trim(),
                        endDate = if (current) "" else end.trim(),
                        currentlyWorking = current,
                        responsibilities = resp.trim()
                    )
                )
            }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QualificationEditorDialog(
    initial: EducationQualification,
    onDismiss: () -> Unit,
    onSave: (EducationQualification) -> Unit
) {
    var level by remember { mutableStateOf(initial.level) }
    var degree by remember { mutableStateOf(initial.degreeName) }
    var subject by remember { mutableStateOf(initial.subject) }
    var board by remember { mutableStateOf(initial.boardOrUniversity) }
    var institution by remember { mutableStateOf(initial.institution) }
    var roll by remember { mutableStateOf(initial.roll) }
    var reg by remember { mutableStateOf(initial.registration) }
    var duration by remember { mutableStateOf(initial.durationYears) }
    var year by remember { mutableStateOf(initial.passingYear) }
    var resultType by remember {
        val allowed = EducationOptions.allowedResultTypesFor(initial.level)
        mutableStateOf(if (initial.resultType in allowed) initial.resultType else allowed.first())
    }
    var resultValue by remember { mutableStateOf(initial.resultValue) }
    var scale by remember {
        mutableStateOf(initial.scale.ifBlank { EducationOptions.defaultScaleFor(initial.level, resultType) })
    }
    var resultError by remember { mutableStateOf<String?>(null) }
    var divClass by remember { mutableStateOf(initial.divisionOrClass) }
    var details by remember { mutableStateOf(initial.details) }

    val degreeOptions = remember(level) { EducationOptions.degreeSuggestionsFor(level) }
    val subjectOptions = remember(level) { EducationOptions.subjectSuggestionsFor(level) }
    val institutionOptions = remember(level) { EducationOptions.institutionSuggestionsFor(level) }
    val allowedResults = remember(level) { EducationOptions.allowedResultTypesFor(level) }
    val boardLabel = remember(level) { EducationOptions.institutionLabelFor(level) }
    val showInstitutionField = level == QualificationLevel.SSC || level == QualificationLevel.HSC || level == QualificationLevel.DIPLOMA
    val showRollReg = level == QualificationLevel.SSC || level == QualificationLevel.HSC || level == QualificationLevel.DIPLOMA
    val showDuration = level == QualificationLevel.BACHELOR || level == QualificationLevel.MASTERS

    val lifecycleOwner = LocalLifecycleOwner.current
    var dhakaYear by remember { mutableStateOf(EducationOptions.currentDhakaYear()) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                dhakaYear = EducationOptions.currentDhakaYear()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val levelOptions = remember { QualificationLevel.entries.map { it.label } }
    val yearOptions = remember(dhakaYear, year) {
        EducationOptions.passingYearOptions(currentYear = dhakaYear, existingYear = year)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.degreeName.isBlank()) "Add Qualification" else "Edit Qualification") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                SelectablePopupField(
                    label = "Education Level",
                    selectedValue = level.label,
                    options = levelOptions,
                    onSelect = { chosenLabel ->
                        val lvl = QualificationLevel.entries.firstOrNull { it.label == chosenLabel } ?: return@SelectablePopupField
                        level = lvl
                        val allowed = EducationOptions.allowedResultTypesFor(lvl)
                        if (resultType !in allowed) {
                            resultType = allowed.first()
                            scale = EducationOptions.defaultScaleFor(lvl, resultType)
                            resultError = if (EducationOptions.usesScale(resultType)) {
                                EducationResultValidator.validate(resultValue, scale)
                            } else null
                        }
                    }
                )
                ContextualDropdownField("Exam / Degree", degree, degreeOptions) { degree = it }
                ContextualDropdownField("Group / Subject", subject, subjectOptions) { subject = it }
                ContextualDropdownField(boardLabel, board, institutionOptions) { board = it }
                if (showInstitutionField) {
                    OutlinedTextField(institution, { institution = it }, label = { Text("School / College / Institute") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                if (showRollReg) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        OutlinedTextField(
                            value = roll,
                            onValueChange = { roll = it },
                            label = { Text("Roll (optional)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = reg,
                            onValueChange = { reg = it },
                            label = { Text("Reg (optional)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                if (showDuration) {
                    ChipSelectorRow("Course Duration (optional)", EducationOptions.DURATION_OPTIONS, duration) { duration = it }
                }
                SelectablePopupField(
                    label = "Passing Year",
                    selectedValue = year,
                    options = yearOptions,
                    placeholder = "Select year",
                    maxMenuHeightDp = 260,
                    onSelect = { year = it }
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    allowedResults.forEach { rt ->
                        FilterChip(
                            selected = resultType == rt,
                            onClick = {
                                resultType = rt
                                scale = EducationOptions.defaultScaleFor(level, rt)
                                resultError = if (EducationOptions.usesScale(rt)) {
                                    EducationResultValidator.validate(resultValue, scale)
                                } else null
                            },
                            label = { Text(rt.label, maxLines = 1) }
                        )
                    }
                }
                if (EducationOptions.usesScale(resultType)) {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            OutlinedTextField(
                                value = resultValue,
                                onValueChange = {
                                    val filtered = EducationResultValidator.filterDecimalInput(it)
                                    resultValue = filtered
                                    resultError = EducationResultValidator.validate(filtered, scale)
                                },
                                label = { Text(resultType.label) },
                                isError = resultError != null,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            SelectablePopupField(
                                label = "Out of",
                                selectedValue = scale,
                                options = EducationOptions.GPA_SCALE_OPTIONS,
                                isError = resultError != null,
                                onSelect = { newScale ->
                                    // Never silently modify existing GPA value — re-validate immediately!
                                    scale = newScale
                                    resultError = EducationResultValidator.validate(resultValue, newScale)
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        resultError?.let { err ->
                            Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                } else if (EducationOptions.usesDivisionOrClass(resultType)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        EducationOptions.DIVISION_CLASS_OPTIONS.forEach { opt ->
                            FilterChip(
                                selected = divClass.equals(opt, ignoreCase = true),
                                onClick = { divClass = "$opt ${resultType.label}" },
                                label = { Text(opt) }
                            )
                        }
                    }
                }
                OutlinedTextField(details, { details = it }, label = { Text("Notes (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(onClick = {
                if (EducationOptions.usesScale(resultType)) {
                    val err = EducationResultValidator.validate(resultValue, scale)
                    if (err != null) {
                        resultError = err
                        return@Button
                    }
                }
                onSave(
                    initial.copy(
                        level = level,
                        degreeName = degree.trim().ifBlank { level.label },
                        subject = subject.trim(),
                        boardOrUniversity = board.trim(),
                        institution = institution.trim(),
                        roll = roll.trim(),
                        registration = reg.trim(),
                        durationYears = if (showDuration) duration.trim() else "",
                        passingYear = year.trim(),
                        resultType = resultType,
                        resultValue = if (EducationOptions.usesScale(resultType)) resultValue.trim() else "",
                        scale = if (EducationOptions.usesScale(resultType)) scale.trim() else "",
                        divisionOrClass = if (EducationOptions.usesDivisionOrClass(resultType)) divClass.trim() else "",
                        details = details.trim()
                    )
                )
            }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

/**
 * Pure-JVM validator for numeric GPA/CGPA and scale inputs (DEF-14).
 * Preserves existing historical records untouched until edited; blocks invalid new/edited saves.
 */
object EducationResultValidator {
    fun filterDecimalInput(raw: String): String {
        val sb = StringBuilder()
        var seenDot = false
        for (ch in raw) {
            when {
                ch.isDigit() -> sb.append(ch)
                ch == '.' && !seenDot -> {
                    seenDot = true
                    sb.append(ch)
                }
            }
        }
        return sb.toString().take(6)
    }

    fun validate(resultValueRaw: String, scaleRaw: String): String? {
        val valTrim = resultValueRaw.trim()
        val scaleTrim = scaleRaw.trim()
        if (valTrim.isEmpty()) return null
        val parsedVal = valTrim.toDoubleOrNull() ?: return "Enter a valid numeric GPA/CGPA."
        if (!parsedVal.isFinite() || parsedVal <= 0.0) return "GPA/CGPA must be greater than 0."
        val parsedScale = scaleTrim.toDoubleOrNull() ?: return "Enter a valid numeric scale (e.g., 5.00 or 4.00)."
        if (!parsedScale.isFinite() || parsedScale <= 0.0) return "Scale must be greater than 0."
        if (parsedVal > parsedScale) return "GPA/CGPA cannot exceed scale ($scaleTrim)."
        return null
    }
}

@Composable
private fun BanglaOnlyTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier
) {
    var tfv by remember { mutableStateOf(TextFieldValue(text = value, selection = TextRange(value.length))) }
    var rejectedNotice by remember { mutableStateOf(false) }

    LaunchedEffect(value) {
        if (value != tfv.text) {
            tfv = TextFieldValue(text = value, selection = TextRange(value.length))
        }
    }

    OutlinedTextField(
        value = tfv,
        onValueChange = { next ->
            val filtered = ProfileInputHelpers.filterBanglaWithCursor(next.text, next.selection.end)
            rejectedNotice = filtered.rejectedAny
            tfv = if (!filtered.rejectedAny) {
                next
            } else {
                TextFieldValue(
                    text = filtered.text,
                    selection = TextRange(filtered.cursorOffset)
                )
            }
            if (filtered.text != value) {
                onValueChange(filtered.text)
            }
        },
        label = { Text(label) },
        supportingText = if (rejectedNotice) {
            { Text("Bangla script only (spaces & Bangla punctuation allowed).") }
        } else null,
        singleLine = true,
        modifier = modifier.fillMaxWidth()
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileDatePickerField(
    label: String,
    isoValue: String,
    error: String?,
    disallowFuture: Boolean,
    onDateSelected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var showPicker by remember { mutableStateOf(false) }
    val displayText = remember(isoValue) { ProfileInputHelpers.formatDisplayDate(isoValue) }
    val semanticLabel = if (displayText.isBlank()) label else "$label: $displayText"

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .semantics {
                        role = Role.Button
                        contentDescription = semanticLabel
                    }
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Pick $label",
                        onClick = { showPicker = true }
                    )
            ) {
                OutlinedTextField(
                    value = displayText,
                    onValueChange = {},
                    readOnly = true,
                    enabled = false,
                    label = { Text(label) },
                    placeholder = { Text("Select date") },
                    isError = error != null,
                    supportingText = error?.let { err -> { Text(err) } },
                    trailingIcon = {
                        Icon(
                            painterResource(R.drawable.ic_calendar),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        disabledTextColor = MaterialTheme.colorScheme.onSurface,
                        disabledBorderColor = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
                        disabledLabelColor = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        disabledPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        disabledTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        disabledSupportingTextColor = MaterialTheme.colorScheme.error
                    ),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clearAndSetSemantics {}
                )
            }
            if (isoValue.isNotBlank()) {
                IconButton(onClick = { onDateSelected("") }) {
                    Icon(
                        painterResource(R.drawable.ic_close),
                        contentDescription = "Clear $label",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }

    if (showPicker) {
        val initialMillis = remember(isoValue) { ProfileInputHelpers.isoToUtcMillis(isoValue) }
        val selectableDates = remember(disallowFuture) {
            object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean =
                    if (disallowFuture) ProfileInputHelpers.isSelectablePastOrToday(utcTimeMillis)
                    else ProfileInputHelpers.isSelectableExpiry(utcTimeMillis)

                override fun isSelectableYear(year: Int): Boolean =
                    if (disallowFuture) year in ProfileInputHelpers.MIN_DOB_YEAR..java.time.LocalDate.now().year
                    else year in ProfileInputHelpers.MIN_EXPIRY_YEAR..ProfileInputHelpers.MAX_EXPIRY_YEAR
            }
        }
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = initialMillis,
            selectableDates = selectableDates
        )
        DatePickerDialog(
            onDismissRequest = { showPicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { millis ->
                            onDateSelected(ProfileInputHelpers.utcMillisToIso(millis))
                        }
                        showPicker = false
                    },
                    enabled = pickerState.selectedDateMillis != null
                ) { Text("OK") }
            },
            dismissButton = {
                TextButton(onClick = { showPicker = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        ) {
            DatePicker(state = pickerState)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectablePopupField(
    label: String,
    selectedValue: String,
    options: List<String>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    isError: Boolean = false,
    maxMenuHeightDp: Int = 280,
    onClear: (() -> Unit)? = null
) {
    var expanded by remember { mutableStateOf(false) }
    var anchorWidthPx by remember { mutableStateOf(0) }
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val semanticLabel = if (selectedValue.isBlank()) label else "$label: $selectedValue"

    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .weight(1f)
                .onGloballyPositioned { anchorWidthPx = it.size.width }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        role = Role.DropdownList
                        contentDescription = semanticLabel
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                    }
                    .clickable(
                        role = Role.DropdownList,
                        onClickLabel = "Select $label",
                        onClick = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            expanded = !expanded
                        }
                    )
            ) {
                OutlinedTextField(
                    value = selectedValue,
                    onValueChange = {},
                    readOnly = true,
                    enabled = false,
                    label = { Text(label) },
                    placeholder = placeholder?.let { p -> { Text(p) } },
                    isError = isError,
                    singleLine = true,
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                    colors = OutlinedTextFieldDefaults.colors(
                        disabledTextColor = MaterialTheme.colorScheme.onSurface,
                        disabledBorderColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
                        disabledLabelColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        disabledPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        disabledTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clearAndSetSemantics {}
                )
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier
                    .then(
                        if (anchorWidthPx > 0) {
                            Modifier.width(with(density) { anchorWidthPx.toDp() })
                        } else {
                            Modifier
                        }
                    )
                    .heightIn(max = maxMenuHeightDp.dp)
            ) {
                options.forEach { opt ->
                    val isSelected = selectedValue.equals(opt, ignoreCase = true)
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = opt,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        },
                        trailingIcon = if (isSelected) {
                            {
                                Icon(
                                    painterResource(R.drawable.ic_check_circle),
                                    contentDescription = "Selected",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        } else null,
                        onClick = {
                            onSelect(opt)
                            expanded = false
                            focusManager.clearFocus()
                        }
                    )
                }
            }
        }
        if (onClear != null && selectedValue.isNotBlank()) {
            IconButton(onClick = onClear) {
                Icon(
                    painterResource(R.drawable.ic_close),
                    contentDescription = "Clear $label",
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContextualDropdownField(
    label: String,
    value: String,
    options: List<String>,
    onValueChange: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var textFieldValue by remember {
        mutableStateOf(TextFieldValue(text = value, selection = TextRange(value.length)))
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(value) {
        if (value != textFieldValue.text) {
            textFieldValue = TextFieldValue(text = value, selection = TextRange(value.length))
        }
    }

    val filtered = remember(value, options) {
        if (value.isBlank()) options else options.filter { it.contains(value, ignoreCase = true) }.ifEmpty { options }
    }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = !expanded }) {
        OutlinedTextField(
            value = textFieldValue,
            onValueChange = { next ->
                textFieldValue = next
                if (next.text != value) {
                    onValueChange(next.text)
                }
                expanded = true
            },
            label = { Text(label) },
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable)
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            filtered.forEach { opt ->
                DropdownMenuItem(
                    text = { Text(opt) },
                    onClick = {
                        textFieldValue = TextFieldValue(text = opt, selection = TextRange(opt.length))
                        onValueChange(opt)
                        expanded = false
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                    }
                )
            }
        }
    }
}

@Composable
private fun CopyableFieldRow(
    label: String,
    value: String,
    sensitive: Boolean,
    onCopy: (String, String, Boolean) -> Unit,
    copyValue: String = value
) {
    if (value.isBlank()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        IconButton(
            onClick = { onCopy(label, copyValue, sensitive) },
            enabled = copyValue.isNotBlank(),
            modifier = Modifier.size(32.dp)
        ) {
            Icon(painterResource(R.drawable.ic_copy), contentDescription = "Copy $label", modifier = Modifier.size(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileImageRow(
    title: String,
    requirementHint: String,
    uploadState: UploadState?,
    isUploaded: Boolean,
    canUpload: Boolean,
    isBusy: Boolean,
    onOpen: () -> Unit,
    onUpload: () -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
                Text(requirementHint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (uploadState == UploadState.QUEUED || uploadState == UploadState.UPLOADING || uploadState == UploadState.FAILED) {
                    Text(
                        text = when (uploadState) {
                            UploadState.QUEUED -> "Queued"
                            UploadState.UPLOADING -> "Uploading…"
                            UploadState.FAILED -> "Upload failed"
                            else -> ""
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (uploadState == UploadState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isUploaded) {
                    TooltipIconAction(
                        iconRes = R.drawable.ic_open_browser,
                        label = "Open $title",
                        enabled = !isBusy,
                        onClick = onOpen
                    )
                }
                TooltipIconAction(
                    iconRes = R.drawable.ic_upload,
                    label = if (isUploaded) "Upload replacement $title" else "Upload $title",
                    tooltip = "Upload $title",
                    enabled = canUpload && !isBusy,
                    showSpinner = isBusy,
                    onClick = onUpload
                )
                if (isUploaded) {
                    TooltipIconAction(
                        iconRes = R.drawable.ic_delete,
                        label = "Delete $title",
                        enabled = !isBusy,
                        tintError = true,
                        onClick = onDelete
                    )
                }
            }
        }
        if (uploadState == UploadState.FAILED) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onRetry, enabled = canUpload && !isBusy) { Text("Retry") }
                TextButton(onClick = onCancel, enabled = !isBusy) { Text("Cancel") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TooltipIconAction(
    iconRes: Int,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    tooltip: String = label,
    tintError: Boolean = false,
    showSpinner: Boolean = false
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(tooltip) } },
        state = rememberTooltipState()
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(48.dp)
        ) {
            if (showSpinner) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = label,
                    tint = when {
                        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                        tintError -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun KitImageValidationDialog(
    review: PendingKitImageReview,
    onResizeToJpeg: () -> Unit,
    onConfirmUpload: () -> Unit,
    onDismiss: () -> Unit
) {
    val label = if (review.isPhoto) "Photo" else "Signature"
    val validation = review.validation
    val spec = validation.spec
    val statusColor = when (validation.status) {
        PortalImageValidationStatus.VALID -> MaterialTheme.colorScheme.primary
        PortalImageValidationStatus.INVALID -> MaterialTheme.colorScheme.error
        PortalImageValidationStatus.REQUIREMENTS_UNAVAILABLE -> MaterialTheme.colorScheme.tertiary
    }
    val previewBitmap = remember(review.tempPath) {
        runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(review.tempPath, opts)
            val maxDim = maxOf(opts.outWidth, opts.outHeight)
            var sample = 1
            while (maxDim / sample > 480) sample *= 2
            BitmapFactory.decodeFile(review.tempPath, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }
    DisposableEffect(previewBitmap) {
        onDispose { previewBitmap?.recycle() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Validate $label") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs + 2.dp)
            ) {
                previewBitmap?.let { bmp ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.White)
                            .padding(Spacing.xs),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "$label preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp, max = 140.dp)
                        )
                    }
                }
                Text(
                    text = "Measured: ${review.inspection.measuredSummary()}",
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium)
                )
                spec?.let {
                    Text(
                        text = "Required (Alljobs): ${it.allowedFormats.joinToString("/") { f -> f.displayName }} · " +
                            "${it.requiredWidth}×${it.requiredHeight} px · " +
                            "max ${ImageInspectionResult.formatKb(it.maxBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = validation.summaryMessage,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = statusColor
                )
                validation.failures.forEach { failure ->
                    Text(
                        text = "• $failure",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                review.resizeError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (validation.canOfferJpegResize && spec != null) {
                    OutlinedButton(
                        onClick = onResizeToJpeg,
                        enabled = !review.isResizing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (review.isResizing) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(Spacing.xs))
                        }
                        Text("Create Resized JPEG (${spec.requiredWidth}×${spec.requiredHeight})")
                    }
                    Text(
                        text = "Creates a temporary JPEG copy only. Your original file is not modified.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirmUpload,
                enabled = validation.status == PortalImageValidationStatus.VALID && !review.isResizing
            ) {
                Text("Upload")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
