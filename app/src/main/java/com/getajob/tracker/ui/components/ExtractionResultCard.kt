package com.getajob.tracker.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.getajob.tracker.ui.theme.Spacing
import com.getajob.tracker.ui.theme.StatusBadge

data class ExtractionDetailItem(
    val label: String,
    val value: String
)

/**
 * Reusable one-result-first extraction display shared by SMS Paste and Document Import
 * (Pass I.2 Phase 2.4):
 * - Displays the single **Best match** prominently (readable values, confidence badge).
 * - Secondary fields / alternatives stay tucked behind **More**.
 * - Keeps an explicit disclaimer that extraction confidence is heuristic, not verified validity.
 */
@Composable
fun ExtractionResultCard(
    badgeLabel: String = "Best match",
    confidencePercent: Int? = null,
    primaryItems: List<ExtractionDetailItem>,
    alternativeItems: List<ExtractionDetailItem> = emptyList(),
    showConfidenceDisclaimer: Boolean = false,
    alwaysShowDetails: Boolean = false,
    modifier: Modifier = Modifier
) {
    var showMore by remember { mutableStateOf(false) }
    val detailsVisible = alwaysShowDetails || showMore

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm + 2.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusBadge(
                    label = if (confidencePercent != null) "$badgeLabel · $confidencePercent%" else badgeLabel,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
                if (!alwaysShowDetails && alternativeItems.isNotEmpty()) {
                    TextButton(
                        onClick = { showMore = !showMore },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp)
                    ) {
                        Text(
                            text = if (showMore) "Hide" else "More (${alternativeItems.size})",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold)
                        )
                    }
                }
            }

            primaryItems.forEach { item ->
                Text(
                    text = "${item.label}: ${item.value}",
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            if (showConfidenceDisclaimer) {
                Text(
                    text = "Extraction match is automated — please verify values before saving.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = detailsVisible && alternativeItems.isNotEmpty()) {
                Column(
                    modifier = Modifier.padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    alternativeItems.forEach { item ->
                        Text(
                            text = "${item.label}: ${item.value}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
