package io.github.homeboxnfc.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.homeboxnfc.HomeboxNfcApplication
import io.github.homeboxnfc.SpeakMode
import io.github.homeboxnfc.nfc.TagBus

@Composable
fun AddScreen(app: HomeboxNfcApplication, vm: AddViewModel = viewModel()) {
    DisposableEffect(vm) {
        TagBus.handler = vm::onTag
        vm.screenShown()
        onDispose {
            TagBus.handler = null
            vm.screenGone()
        }
    }
    val ui by vm.ui.collectAsStateWithLifecycle()
    // Items added offline that haven't been sent yet.
    val waiting by app.store.outbox.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Camera: started whenever the view model asks for a photo.
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken -> vm.onPhotoResult(taken) }
    LaunchedEffect(ui.photoRequest) {
        val req = ui.photoRequest ?: return@LaunchedEffect
        vm.photoStarted(req)
        try {
            camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.files", req.file))
        } catch (e: Exception) {
            vm.onPhotoResult(false) // no camera app
        }
    }

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { ui.message?.let { MessageCard(it, ui.messageKind) } }
        item {
            SpeakToggle(app, SpeakMode.ADD, "Says each new item's name")
            ToggleRow("Take a photo of each item", "Opens the camera after the tag is written", ui.photo, vm::setPhoto)
            if (ui.photo) {
                ToggleRow(
                    "Make photos smaller",
                    "Scales them to ${io.github.homeboxnfc.PhotoShrink.MAX_EDGE} px before uploading. Faster on weak Wi-Fi; off uploads the full photo.",
                    ui.photoSmaller,
                    vm::setPhotoSmaller,
                )
            }
            OutlinedTextField(
                value = ui.name,
                onValueChange = vm::setName,
                label = { Text("Name for the next item") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                supportingText = { Text("Leave empty for a short name like \"Item 3f9c\" that you can change in Homebox later.") },
            )
            Text(
                "Works offline too: items are sent to Homebox when you're back online. Until then their tags " +
                    "link to a Homebox search for the tag, and Fix tag or Inventory swaps in the item's own link later.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
            )
            LocationHeader(app, "Add to", ui.location?.path, ui.picking || ui.location == null) { vm.showPicker(!ui.picking) }
        }

        if (ui.picking || ui.location == null) {
            locationList(ui.locations, ui.location?.id, vm::pickLocation)
            return@LazyColumn
        }

        if (ui.added.isNotEmpty()) {
            item { Text("Added", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp)) }
        }
        items(ui.added, key = { it.key }) { item ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "In ${item.locationName}" + when (item.photo) {
                                PhotoState.NONE -> ""
                                PhotoState.TAKING -> " · taking photo"
                                PhotoState.UPLOADING -> " · uploading photo…"
                                PhotoState.DONE -> " · photo added"
                                PhotoState.FAILED -> " · photo failed: ${item.photoError}"
                                PhotoState.QUEUED -> if (waiting.any { it.entityId == item.id }) " · photo waiting" else " · photo added"
                            } + if (waiting.any { it.entityId == item.id }) " · waiting to be sent" else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    when (item.photo) {
                        PhotoState.FAILED -> TextButton(onClick = { vm.retryPhoto(item) }) { Text("Retry") }
                        PhotoState.NONE -> TextButton(onClick = { vm.retakePhoto(item) }) { Text("Photo") }
                        else -> Unit
                    }
                    TextButton(onClick = {
                        runCatching {
                            val id = app.store.realId(item.id)
                            val url = app.store.uidOfPending(id)?.let { app.homebox.searchUrl(it) } ?: app.homebox.entityUrl(id, false)
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        }
                    }) { Text("Open") }
                }
            }
        }
    }
}
