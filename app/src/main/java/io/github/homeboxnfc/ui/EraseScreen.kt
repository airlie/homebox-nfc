package io.github.homeboxnfc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.homeboxnfc.HomeboxNfcApplication
import io.github.homeboxnfc.nfc.TagBus

@Composable
fun EraseScreen(app: HomeboxNfcApplication, vm: EraseViewModel = viewModel()) {
    DisposableEffect(vm) {
        TagBus.handler = vm::onTag
        onDispose {
            TagBus.handler = null
            vm.disarm()
        }
    }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val o = ui.options
    val context = LocalContext.current
    val nfcTag = app.prefs.nfcTagName.trim()
    val nfcField = app.prefs.nfcFieldName.trim()

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item { ui.message?.let { MessageCard(it, ui.messageKind) } }

        // The safety switch: red, at the top, and off every time the screen opens.
        item {
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Filled.Warning, contentDescription = null)
                        Text(
                            "Erasing wipes everything on each tag you tap, Homebox tag or not. It can't be undone. " +
                                "Use it before giving tagged containers away.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Erase tags I tap",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Switch(checked = ui.armed, onCheckedChange = vm::setArmed)
                    }
                    Text(
                        "Turns itself off when you leave this screen.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        item {
            ToggleRow(
                "Write a link after erasing",
                "Instead of leaving the tag empty, so whoever finds it learns what it was for",
                o.replace,
            ) { vm.setOptions(o.copy(replace = it)) }
            if (o.replace) {
                OutlinedTextField(
                    value = o.replaceUrl,
                    onValueChange = { vm.setOptions(o.copy(replaceUrl = it)) },
                    label = { Text("Link to write") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        item {
            HorizontalDivider(Modifier.padding(top = 12.dp, bottom = 4.dp))
            Text("In Homebox", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Text(
                "For tags that were for a Homebox entry. Sent like other changes, so it works offline.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ToggleRow(
                "Unmark as tagged",
                listOfNotNull(
                    nfcTag.ifBlank { null }?.let { "Removes the $it tag" },
                    nfcField.ifBlank { null }?.let { "clears the $it field" },
                ).joinToString(" and ").ifBlank { "Nothing to do: both are turned off in Settings" },
                o.unmark,
            ) { vm.setOptions(o.copy(unmark = it)) }
            ToggleRow("Record as given away", "Sets Homebox's Sold to and Sold date", o.sold) {
                vm.setOptions(o.copy(sold = it))
            }
            if (o.sold) {
                OutlinedTextField(
                    value = o.soldTo,
                    onValueChange = { vm.setOptions(o.copy(soldTo = it)) },
                    label = { Text("Sold to") },
                    placeholder = { Text("Donated, a friend's name, a shop…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            ToggleRow("Add a Homebox tag", null, o.addTag) { vm.setOptions(o.copy(addTag = it)) }
            if (o.addTag) {
                OutlinedTextField(
                    value = o.tagName,
                    onValueChange = { vm.setOptions(o.copy(tagName = it)) },
                    label = { Text("Tag name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            ToggleRow("Add to the start of the name", null, o.prefix) { vm.setOptions(o.copy(prefix = it)) }
            if (o.prefix) {
                OutlinedTextField(
                    value = o.prefixText,
                    onValueChange = { vm.setOptions(o.copy(prefixText = it)) },
                    label = { Text("Name prefix") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("\"Box 12\" becomes \"${o.prefixText}Box 12\"") },
                )
            }
            ToggleRow("Archive it", "Hides it from Homebox's item lists; it can be unarchived later", o.archive) {
                vm.setOptions(o.copy(archive = it))
            }
        }

        if (ui.erased.isNotEmpty()) {
            item {
                HorizontalDivider(Modifier.padding(top = 12.dp, bottom = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Erased (${ui.erased.size})",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    OutlinedButton(onClick = { vm.report()?.let { shareText(context, it) } }) { Text("Share list") }
                    TextButton(onClick = vm::clearList) { Text("Clear") }
                }
            }
        }
        items(ui.erased, key = { it.key }) { e ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(e.name ?: "Other tag", style = MaterialTheme.typography.titleSmall)
                    val detail = listOfNotNull(e.path, e.other, e.homebox?.let { "Homebox: $it" }).joinToString(" · ")
                    if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
