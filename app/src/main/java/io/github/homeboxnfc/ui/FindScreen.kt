package io.github.homeboxnfc.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.homeboxnfc.HomeboxNfcApplication
import io.github.homeboxnfc.SpeakMode
import io.github.homeboxnfc.nfc.TagBus

@Composable
fun FindScreen(app: HomeboxNfcApplication, vm: FindViewModel = viewModel()) {
    DisposableEffect(vm) {
        TagBus.handler = vm::onTag
        onDispose { TagBus.handler = null }
    }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val view by app.store.view.collectAsStateWithLifecycle()
    val results = remember(ui.query, view) { vm.search(ui.query) }
    val focus = LocalFocusManager.current
    val target = ui.target

    LazyColumn(Modifier.padding(horizontal = 16.dp)) {
        item {
            ui.message?.let { MessageCard(it, ui.messageKind) }
            SpeakToggle(app, SpeakMode.FIND, "Says \"Found it\", \"It's in here\" or \"No\"")
        }

        if (target != null) {
            item {
                Card(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (ui.found) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                    ),
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (ui.found) "Found" else "Looking for", style = MaterialTheme.typography.labelLarge)
                        Text(target.name, style = MaterialTheme.typography.headlineMedium)
                        if (target.path.isNotBlank()) {
                            Text("Homebox has it in ${target.path}", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                TextButton(onClick = { vm.select(null) }) { Text("Find something else") }
            }
            return@LazyColumn
        }

        item {
            OutlinedTextField(
                value = ui.query,
                onValueChange = vm::setQuery,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                singleLine = true,
                placeholder = { Text("What are you looking for?") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (ui.query.isNotEmpty()) {
                        IconButton(onClick = { vm.setQuery("") }) { Icon(Icons.Filled.Clear, contentDescription = "Clear") }
                    }
                },
            )
            SavedDataLine(app)
            if (ui.query.isNotBlank() && results.isEmpty()) {
                Text("Nothing matches.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(results, key = { it.id }) { opt ->
            ListItem(
                modifier = Modifier.clickable { focus.clearFocus(); vm.select(opt) },
                headlineContent = { Text(opt.name) },
                supportingContent = { if (opt.path.isNotBlank()) Text(opt.path) },
                leadingContent = { if (opt.isLocation) Icon(Icons.Filled.Place, contentDescription = "Location") },
                trailingContent = { if (opt.tagged) Icon(Icons.Filled.Check, contentDescription = "Tagged") },
            )
        }
    }
}
