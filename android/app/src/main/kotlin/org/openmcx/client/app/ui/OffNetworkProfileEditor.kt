//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import org.openmcx.client.offnetwork.OffNetworkProfile

@Composable
internal fun OffNetworkProfileEditor(
    profile: OffNetworkProfile?,
    onSave: (OffNetworkProfile) -> Unit,
) {
    var identityId by rememberSaveable(profile) {
        mutableStateOf(profile?.identity?.id.orEmpty())
    }
    var identityName by rememberSaveable(profile) {
        mutableStateOf(profile?.identity?.displayName.orEmpty())
    }
    var groupId by rememberSaveable(profile) {
        mutableStateOf(profile?.group?.id.orEmpty())
    }
    var groupName by rememberSaveable(profile) {
        mutableStateOf(profile?.group?.displayName.orEmpty())
    }

    val candidate = remember(identityId, identityName, groupId, groupName) {
        runCatching {
            OffNetworkProfile(
                identity = OffNetworkProfile.Identity(identityId, identityName),
                group = OffNetworkProfile.Group(groupId, groupName),
            )
        }.getOrNull()
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "All four fields are required. Names may contain spaces; IDs may not. " +
                "Use printable characters.",
            style = MaterialTheme.typography.bodySmall,
        )

        OutlinedTextField(
            value = identityId,
            onValueChange = { identityId = it },
            label = { Text("Identity ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
                .testTag("off-network-identity-id"),
        )

        OutlinedTextField(
            value = identityName,
            onValueChange = { identityName = it },
            label = { Text("Identity name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
                .testTag("off-network-identity-name"),
        )

        OutlinedTextField(
            value = groupId,
            onValueChange = { groupId = it },
            label = { Text("Group ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
                .testTag("off-network-group-id"),
        )

        OutlinedTextField(
            value = groupName,
            onValueChange = { groupName = it },
            label = { Text("Group name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
                .testTag("off-network-group-name"),
        )

        Button(
            onClick = { candidate?.let(onSave) },
            enabled = candidate != null && candidate != profile,
            modifier = Modifier.testTag("off-network-save-profile"),
        ) {
            Text("Save local profile")
        }
    }
}