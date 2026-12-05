package com.tailconnector.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tailconnector.app.transfer.TransferFormatters
import com.tailconnector.app.transfer.TransferProgressState
import com.tailconnector.app.transfer.TransferStatus
import com.tailconnector.app.ui.theme.statusColors

/**
 * Progress of one Taildrop transfer. [trailing] hosts the actions, which differ
 * between a compact card on the main screen and the share sheet.
 */
@Composable
fun TransferCard(
    state: TransferProgressState,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val status = MaterialTheme.statusColors
    val active = state.isActive
    val failed = state.status == TransferStatus.FAILED
    val cardBg = when {
        active -> scheme.secondaryContainer
        failed -> scheme.errorContainer
        else -> scheme.surfaceContainerHigh
    }
    val cardFg = when {
        active -> scheme.onSecondaryContainer
        failed -> scheme.onErrorContainer
        else -> scheme.onSurface
    }
    val (icon, iconTint) = when (state.status) {
        TransferStatus.PREPARING -> Icons.Rounded.CloudUpload to scheme.primary
        TransferStatus.TRANSFERRING -> Icons.Rounded.CloudUpload to scheme.primary
        TransferStatus.COMPLETED -> Icons.Rounded.CheckCircle to status.ok
        TransferStatus.FAILED -> Icons.Rounded.ErrorOutline to scheme.onErrorContainer
        TransferStatus.CANCELLED -> Icons.Rounded.Cancel to scheme.onSurfaceVariant
    }
    val title = when (state.status) {
        TransferStatus.PREPARING -> "Preparing to send to ${state.targetName}"
        TransferStatus.TRANSFERRING -> "Sending to ${state.targetName}"
        TransferStatus.COMPLETED -> "Sent to ${state.targetName}"
        TransferStatus.FAILED -> "Couldn't send to ${state.targetName}"
        TransferStatus.CANCELLED -> "Transfer cancelled"
    }
    val subtitle = when {
        active && state.totalFiles > 1 -> "File ${state.fileIndex + 1} of ${state.totalFiles} · ${state.fileName}"
        state.status == TransferStatus.COMPLETED && state.totalFiles > 1 -> "${state.succeededCount} of ${state.totalFiles} files"
        else -> state.fileName
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = cardBg, contentColor = cardFg)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(icon, containerColor = cardFg.copy(alpha = 0.12f), contentColor = iconTint)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cardFg.copy(alpha = 0.75f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                trailing()
            }

            if (active) {
                Spacer(Modifier.height(12.dp))
                val progressModifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                val frac = state.fraction
                if (frac != null) {
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = progressModifier,
                        color = iconTint,
                        trackColor = cardFg.copy(alpha = 0.15f),
                        strokeCap = StrokeCap.Round
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = progressModifier,
                        color = iconTint,
                        trackColor = cardFg.copy(alpha = 0.15f),
                        strokeCap = StrokeCap.Round
                    )
                }
                val summary = TransferFormatters.formatProgressSummary(state)
                if (summary.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.End,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else {
                state.errorMessage?.let { message ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
