package com.example.arcana.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.arcana.R
import com.example.arcana.domain.model.ChangeType
import com.example.arcana.domain.model.UserChange
import com.example.arcana.ui.theme.ArcanaAmber
import com.example.arcana.ui.theme.ArcanaBackgroundLight
import com.example.arcana.ui.theme.ArcanaGlow

private const val MAX_LISTED_CHANGES = 3

/** Tells the user which changes the server does not have, and lets them decide about refused ones. */
@Composable
fun UnsentChangesCard(
    waitingCount: Int,
    refused: List<UserChange>,
    onRetry: () -> Unit,
    onDiscard: () -> Unit
) {
    if (waitingCount == 0 && refused.isEmpty()) return

    Column(
        modifier = Modifier
            .background(ArcanaBackgroundLight.copy(alpha = 0.7f), MaterialTheme.shapes.large)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (waitingCount > 0) {
            Text(
                text = pluralStringResource(R.plurals.sync_pending_changes, waitingCount, waitingCount),
                color = ArcanaGlow
            )
        }
        if (refused.isNotEmpty()) {
            Text(
                text = pluralStringResource(R.plurals.sync_refused_changes, refused.size, refused.size),
                color = ArcanaAmber
            )
            refused.take(MAX_LISTED_CHANGES).forEach { change ->
                Text(
                    text = stringResource(
                        change.type.labelId(),
                        change.name ?: change.userId.toString(),
                        change.refusedCode ?: 0
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = ArcanaGlow
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRetry) {
                    Text(stringResource(R.string.action_retry), color = ArcanaGlow)
                }
                OutlinedButton(onClick = onDiscard) {
                    Text(stringResource(R.string.action_discard), color = ArcanaGlow)
                }
            }
        }
    }
}

private fun ChangeType.labelId(): Int = when (this) {
    ChangeType.CREATE -> R.string.sync_refused_create
    ChangeType.UPDATE -> R.string.sync_refused_update
    ChangeType.DELETE -> R.string.sync_refused_delete
}
