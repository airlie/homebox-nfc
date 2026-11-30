package io.github.homeboxnfc.ui

import android.app.Application
import android.nfc.Tag
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.homeboxnfc.HomeboxNfcApplication
import io.github.homeboxnfc.SpeakMode
import io.github.homeboxnfc.homebox.HomeboxException
import io.github.homeboxnfc.nfc.NfcTags
import io.github.homeboxnfc.nfc.TagException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

enum class PhotoState { NONE, TAKING, UPLOADING, DONE, FAILED, QUEUED }

data class AddedItem(
    val key: Long,
    val id: String,
    val name: String,
    val locationName: String,
    val photo: PhotoState = PhotoState.NONE,
    val photoError: String? = null,
)

/** A photo the screen should take for [itemKey], saved to [file]. */
data class PhotoRequest(val itemKey: Long, val file: File)

data class AddUi(
    val locations: List<LocationOption> = emptyList(),
    val location: InvLocation? = null,
    val picking: Boolean = true,
    /** Name for the next item. Blank = automatic ("Item 3f9c"). */
    val name: String = "",
    val photo: Boolean = false,
    /** Shrink photos before uploading. */
    val photoSmaller: Boolean = false,
    val added: List<AddedItem> = emptyList(),
    val photoRequest: PhotoRequest? = null,
    val message: String? = null,
    val messageKind: MessageKind = MessageKind.INFO,
)

/**
 * Add: tap a blank tag to create a new Homebox item in the chosen location, write the tag
 * for it, and optionally take its photo. Tap one tag to add one item, or keep tapping for a batch.
 *
 * Without a connection, the new item is queued instead (it's created when Homebox is reachable),
 * and its tag gets a search link for the tag's ID, since Homebox hasn't given it an ID yet. The
 * search finds the item once it exists, and Fix tag (or Inventory) swaps in the item's own link.
 * New items only go into locations, and only Homebox locations can be picked, so nothing added
 * offline ever needs to hold another item before it has synced.
 */
class AddViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as HomeboxNfcApplication
    private val prefs = app.prefs
    private val store = app.store
    private val writer = TagWriter(app)
    private val keys = AtomicLong()

    /** An item Homebox has (or may have) that has no tag yet. */
    private data class Pending(val id: String?, val name: String, val loc: InvLocation)

    /**
     * Created in Homebox, but its tag write failed: the next tap writes this instead of creating
     * another, in the location it was created in.
     */
    @Volatile private var unwritten: Pending? = null

    @Volatile private var armedOverwriteUid: String? = null

    private val _ui = MutableStateFlow(AddUi(photo = prefs.addPhoto, photoSmaller = prefs.addPhotoSmaller))
    val ui: StateFlow<AddUi> = _ui.asStateFlow()

    init {
        viewModelScope.launch {
            store.view.collect { v -> _ui.update { it.copy(locations = v?.index?.locationOptions.orEmpty()) } }
        }
        store.refreshIfOlderThan(60_000)
    }

    fun showPicker(show: Boolean) = _ui.update { it.copy(picking = show || it.location == null) }

    fun pickLocation(option: LocationOption) = setLocation(InvLocation(option.node.id, option.node.name, option.path))

    private fun setLocation(loc: InvLocation) {
        _ui.update { it.copy(location = loc, picking = false) }
        say("Adding to ${loc.name}. Tap a blank tag to add an item.", MessageKind.INFO)
    }

    fun setName(name: String) = _ui.update { it.copy(name = name) }

    fun setPhoto(on: Boolean) {
        prefs.addPhoto = on
        _ui.update { it.copy(photo = on) }
    }

    fun setPhotoSmaller(on: Boolean) {
        prefs.addPhotoSmaller = on
        _ui.update { it.copy(photoSmaller = on) }
    }

    /** Called on the NFC thread. */
    fun onTag(tag: Tag) {
        val uid = NfcTags.uid(tag)
        val snap = try {
            NfcTags.read(tag)
        } catch (e: TagException) {
            app.feedback.error()
            say(e.message.orEmpty(), MessageKind.ERROR)
            return
        }
        val view = store.view.value
        val parsed = snap.url?.let { app.store.parseTagUrl(it) }
        if (parsed != null) {
            val (isLocationUrl, id) = parsed
            val node = view?.index?.get(id)
            if (isLocationUrl || node?.isLocation == true) {
                app.feedback.success()
                setLocation(
                    InvLocation(id, node?.name ?: "Unknown location", node?.let { view.index.pathOf(id) } ?: "Not in the saved data")
                )
            } else {
                app.feedback.warning()
                say("That tag is already for ${node?.name ?: "a Homebox item"}. Use a blank tag.", MessageKind.WARNING)
            }
            return
        }

        val loc = _ui.value.location
        if (loc == null) {
            app.feedback.warning()
            say("Pick a location first. $PICK_LOCATION_HINT", MessageKind.WARNING)
            return
        }
        if (!snap.isEmpty && uid != armedOverwriteUid) {
            armedOverwriteUid = uid
            app.feedback.warning()
            say("This tag isn't blank (${snap.url ?: "${snap.recordCount} record(s)"}). Tap it again to use it anyway.", MessageKind.WARNING)
            return
        }
        armedOverwriteUid = null

        // Create the item, unless the last one is still waiting for its tag.
        val pending = unwritten ?: run {
            val name = _ui.value.name.trim().ifBlank { autoName(uid, view?.index) }
            // No connection (or Homebox didn't answer): add it offline instead.
            if (store.looksOffline()) return addOffline(tag, uid, name, loc, checkLostCreate = false)
            val id = try {
                app.homebox.createItem(name, loc.id)
            } catch (e: HomeboxException) {
                if (e.kind == HomeboxException.Kind.NETWORK) {
                    // Homebox may have saved it and only the reply was lost: the queued create checks first.
                    return addOffline(tag, uid, name, loc, checkLostCreate = true)
                }
                app.feedback.error()
                say("Couldn't add the item: ${e.message}", MessageKind.ERROR)
                return
            }
            Pending(id, name, loc).also { unwritten = it }
        }
        val id = pending.id!!
        val name = pending.name
        val itemLoc = pending.loc

        when (val r = writer.write(tag, id, isLocation = false, name = name, force = true)) {
            is TagWriter.Result.Written -> {
                unwritten = null
                writer.queueMark(id, name, r.uid, parentId = itemLoc.id)
                added(tag, id, name, itemLoc, offline = false)
            }
            is TagWriter.Result.SameAsLast -> {
                app.feedback.warning()
                say("That's the tag you just wrote. Use a new blank tag.", MessageKind.WARNING)
            }
            is TagWriter.Result.ConfirmOverwrite -> {
                app.feedback.warning()
                say(r.message, MessageKind.WARNING)
            }
            is TagWriter.Result.Failed -> {
                app.feedback.error()
                say(
                    "Added $name to ${itemLoc.name} in Homebox, but writing the tag failed: ${r.message} Tap a blank tag again to finish it.",
                    MessageKind.ERROR,
                )
            }
        }
    }

    /**
     * Adds the item without Homebox: writes a search link for the tag's ID, then queues the new
     * item, which is created once Homebox is reachable.
     */
    private fun addOffline(tag: Tag, uid: String, name: String, loc: InvLocation, checkLostCreate: Boolean) {
        val id = io.github.homeboxnfc.data.HomeboxStore.pendingId(uid)
        when (val r = writer.write(tag, id, isLocation = false, name = name, force = true)) {
            is TagWriter.Result.Written -> {
                val fields = buildMap {
                    prefs.nfcFieldName.trim().takeIf { it.isNotBlank() }?.let { put(it, r.uid) }
                    prefs.verifiedFieldName.trim().takeIf { it.isNotBlank() }?.let { put(it, java.time.LocalDate.now().toString()) }
                }
                store.queueCreate(r.uid, name, loc.id, fields, checkLostCreate)
                added(tag, id, name, loc, offline = true)
            }
            is TagWriter.Result.SameAsLast -> {
                app.feedback.warning()
                say("That's the tag you just wrote. Use a new blank tag.", MessageKind.WARNING)
            }
            is TagWriter.Result.ConfirmOverwrite -> {
                app.feedback.warning()
                say(r.message, MessageKind.WARNING)
            }
            is TagWriter.Result.Failed -> {
                app.feedback.error()
                say("Couldn't write the tag: ${r.message} Nothing was added. Tap a blank tag to try again.", MessageKind.ERROR)
            }
        }
    }

    /** The tag is written and the item is (or will be) in Homebox. */
    private fun added(tag: Tag, id: String, name: String, loc: InvLocation, offline: Boolean) {
        app.feedback.success()
        val key = keys.incrementAndGet()
        val takePhoto = _ui.value.photo
        val item = AddedItem(key, id, name, loc.name, if (takePhoto) PhotoState.TAKING else PhotoState.NONE)
        _ui.update { it.copy(name = "", added = (listOf(item) + it.added).take(100)) }
        app.speaker.speak(SpeakMode.ADD, name)
        say(
            "✓ Added $name to ${loc.name}." +
                (if (offline) " No connection, so it will be sent to Homebox when you're back online." else "") +
                if (takePhoto) " Take the phone away from the tag to open the camera." else " Tap another blank tag to add more.",
            MessageKind.SUCCESS,
        )
        if (takePhoto) openCameraWhenTagRemoved(tag, PhotoRequest(key, photoFile(id)))
    }

    // ---- photos ---------------------------------------------------------------------------

    /**
     * Opening the camera pauses the app, which stops it catching tags. If the tag just written
     * were still against the phone, Android would then open its link in the browser. So wait
     * until the tag is out of range first.
     */
    private fun openCameraWhenTagRemoved(tag: Tag, request: PhotoRequest) {
        // Only one photo at a time: an earlier one that never got the camera gets its Photo button back.
        dropPendingPhoto()
        waitJob = viewModelScope.launch(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + 120_000
            while (NfcTags.isPresent(tag)) {
                if (System.currentTimeMillis() > deadline) {
                    setPhoto(request.itemKey, PhotoState.NONE, null)
                    say("Photo skipped because the tag stayed in range. Use the Photo button to add one.", MessageKind.INFO)
                    return@launch
                }
                delay(250)
            }
            if (screenOpen) _ui.update { it.copy(photoRequest = request) } else setPhoto(request.itemKey, PhotoState.NONE, null)
        }
    }

    @Volatile private var waitJob: kotlinx.coroutines.Job? = null

    /** Whether the Add items screen is showing (only then may the camera be opened). */
    @Volatile private var screenOpen = false

    fun screenShown() {
        screenOpen = true
    }

    /** The screen is going away: don't open the camera later by surprise. */
    fun screenGone() {
        screenOpen = false
        dropPendingPhoto()
    }

    /** Cancels a photo that's waiting for the tag to go or for the camera to open. */
    private fun dropPendingPhoto() {
        waitJob?.cancel()
        waitJob = null
        val queued = _ui.value.photoRequest
        _ui.update { it.copy(photoRequest = null) }
        _ui.value.added.filter { it.photo == PhotoState.TAKING && it.key != awaiting?.itemKey }.forEach {
            setPhoto(it.key, PhotoState.NONE, null)
        }
        queued?.file?.delete()
    }

    /** The request the camera is open for (kept here so it survives the screen being rebuilt). */
    @Volatile private var awaiting: PhotoRequest? = null

    /** The screen has started the camera for [request]. */
    fun photoStarted(request: PhotoRequest) {
        awaiting = request
        _ui.update { it.copy(photoRequest = null) }
    }

    /** Camera result. */
    fun onPhotoResult(taken: Boolean) {
        val request = awaiting ?: return
        awaiting = null
        onPhotoTaken(request, taken)
    }

    private fun onPhotoTaken(request: PhotoRequest, taken: Boolean) {
        if (!taken || !request.file.exists() || request.file.length() == 0L) {
            request.file.delete()
            setPhoto(request.itemKey, PhotoState.NONE, null)
            say("No photo taken. Tap another blank tag to add more.", MessageKind.INFO)
            return
        }
        upload(request)
    }

    fun retryPhoto(item: AddedItem) {
        val file = photoFile(item.id)
        if (file.exists()) upload(PhotoRequest(item.key, file)) else retakePhoto(item)
    }

    fun retakePhoto(item: AddedItem) {
        dropPendingPhoto()
        setPhoto(item.key, PhotoState.TAKING, null)
        _ui.update { it.copy(photoRequest = PhotoRequest(item.key, photoFile(item.id))) }
    }

    private fun upload(request: PhotoRequest) {
        val found = _ui.value.added.firstOrNull { it.key == request.itemKey } ?: return
        // Added offline and not created yet: the photo goes up right after the item is created.
        if (store.isPending(found.id) && store.attachPhoto(found.id, request.file)) {
            setPhoto(found.key, PhotoState.QUEUED, null)
            say("Photo saved. It will be uploaded with ${found.name}. Tap another blank tag to add more.", MessageKind.SUCCESS)
            return
        }
        val item = found.copy(id = store.realId(found.id))
        setPhoto(item.key, PhotoState.UPLOADING, null)
        viewModelScope.launch {
            val error = try {
                withContext(Dispatchers.IO) {
                    val small = if (prefs.addPhotoSmaller) io.github.homeboxnfc.PhotoShrink.shrink(request.file) else null
                    try {
                        app.homebox.uploadPhoto(item.id, small ?: request.file)
                    } finally {
                        small?.delete()
                    }
                }
                null
            } catch (e: HomeboxException) {
                e.message
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            if (error == null) {
                request.file.delete()
                setPhoto(item.key, PhotoState.DONE, null)
                say("✓ Photo added to ${item.name}. Tap another blank tag to add more.", MessageKind.SUCCESS)
            } else {
                setPhoto(item.key, PhotoState.FAILED, error)
                say("Couldn't upload the photo for ${item.name}: $error", MessageKind.ERROR)
            }
        }
    }

    private fun setPhoto(key: Long, state: PhotoState, error: String?) = _ui.update { s ->
        s.copy(added = s.added.map { if (it.key == key) it.copy(photo = state, photoError = error) else it })
    }

    // In files, not cache: a photo for an item added offline may wait a while to be uploaded.
    private fun photoFile(id: String) = File(File(app.filesDir, "photos").apply { mkdirs() }, "${id.replace(':', '-')}.jpg")

    private fun say(message: String, kind: MessageKind) = _ui.update { it.copy(message = message, messageKind = kind) }

    companion object {
        /**
         * "Item 3f9c": four hex characters from a hash of the tag's ID, so the same tag always
         * suggests the same name. Longer if that name is already taken.
         */
        fun autoName(uid: String, index: TreeIndex?): String {
            val hex = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray()).joinToString("") { "%02x".format(it) }
            val taken = index?.all?.map { it.name.lowercase() }?.toSet().orEmpty()
            for (len in 4..hex.length step 2) {
                val name = "Item ${hex.take(len)}"
                if (name.lowercase() !in taken) return name
            }
            return "Item $hex"
        }
    }
}
