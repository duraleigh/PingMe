// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.inbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.pingme.app.R

/**
 * The plain question before blocking (UI_DESIGN.md 3.4), the same from Chat details and from
 * a row's press-and-hold sheet. Where the network takes spam reports (Google Messages) a tick
 * box offers one, off until ticked: a report hands the chat's recent messages to the network.
 */
@Composable
internal fun BlockDialog(
    name: String,
    network: String,
    canReportSpam: Boolean,
    onBlock: (reportSpam: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var report by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.details_block_confirm, name, network))
                if (canReportSpam) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(report, role = Role.Checkbox) { report = it },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(report, onCheckedChange = null)
                        Text(
                            stringResource(R.string.block_report_spam, network),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton({
                onDismiss()
                onBlock(canReportSpam && report)
            }) { Text(stringResource(R.string.details_block), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
