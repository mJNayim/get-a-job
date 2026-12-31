package com.getajob.tracker.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.getajob.tracker.R

/**
 * Single shared destructive confirmation dialog used identically by **Applied** (`PipelineScreen`)
 * and **Documents** (`DocumentsScreen`) for permanent recruitment-level deletion.
 */
@Composable
fun RecruitmentDeleteConfirmDialog(
    postTitle: String,
    docCount: Int,
    hasCredential: Boolean,
    isAppliedOrTracked: Boolean,
    isDeleting: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (!isDeleting) onDismiss() },
        title = {
            Text(
                if (isAppliedOrTracked) "Delete recruitment permanently?" else "Remove saved job?"
            )
        },
        text = {
            Text(
                if (isAppliedOrTracked) {
                    "Deleting \"$postTitle\" removes this recruitment and all associated data:\n\n" +
                        "• Local recruitment record, reminders, and alarms\n" +
                        "• Associated documents ($docCount)${if (hasCredential) " and saved User ID & Password" else ""}\n" +
                        "• Its Google Drive recruitment folder and uploaded files (permanent delete, not Trash)\n\n" +
                        "The organization folder, other recruitments, and whole-app backups are kept safe."
                } else {
                    "This removes \"$postTitle\" from Saved. Any documents or credentials already saved remain intact."
                }
            )
        },
        confirmButton = {
            TextButton(
                enabled = !isDeleting,
                onClick = onConfirm
            ) {
                Text(
                    if (isDeleting) "Deleting…" else if (isAppliedOrTracked) "Delete Permanently" else "Remove",
                    color = MaterialTheme.colorScheme.error
                )
            }
        },
        dismissButton = {
            TextButton(
                enabled = !isDeleting,
                onClick = onDismiss
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
