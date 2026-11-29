package io.github.homeboxnfc.ui

import android.app.Application
import android.nfc.Tag
import androidx.lifecycle.AndroidViewModel
import io.github.homeboxnfc.HomeboxNfcApplication
import io.github.homeboxnfc.nfc.NfcTags
import io.github.homeboxnfc.nfc.TagException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong

data class ErasedTag(
    val key: Long,
    val uid: String,
    /** The Homebox entry the tag was for, if any. */
    val name: String?,
    val path: String?,
    /** For non-Homebox tags: what was on it, in a few words. */
    val other: String?,
    /** What was queued for Homebox, e.g. "unmarked, archived". */
    val homebox: String?,
)

/** Settings for Erase, kept in Prefs. */
data class EraseOptions(
    val replace: Boolean,
    val replaceUrl: String,
    val unmark: Boolean,
    val sold: Boolean,
    val soldTo: String,
    val addTag: Boolean,
    val tagName: String,
    val prefix: Boolean,
    val prefixText: String,
    val archive: Boolean,
)

data class EraseUi(
    /** Off every time the screen opens: erasing has to be switched on deliberately. */
    val armed: Boolean = false,
    val options: EraseOptions,
    val erased: List<ErasedTag> = emptyList(),
    val message: String? = null,
    val messageKind: MessageKind = MessageKind.INFO,
)

/**
 * Erase tags: wipes every tag tapped (for giving containers away), optionally writing a
 * replacement link, and optionally updating the Homebox entries the tags were for. Keeps a
 * list of what was erased to share.
 */
class EraseViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as HomeboxNfcApplication
    private val prefs = app.prefs
    private val keys = AtomicLong()

    private val _ui = MutableStateFlow(EraseUi(options = loadOptions()))
    val ui: StateFlow<EraseUi> = _ui.asStateFlow()

    private fun loadOptions() = EraseOptions(
        replace = prefs.eraseReplace,
        replaceUrl = prefs.eraseReplaceUrl,
        unmark = prefs.eraseUnmark,
        sold = prefs.eraseSold,
        soldTo = prefs.eraseSoldTo,
        addTag = prefs.eraseAddTag,
        tagName = prefs.eraseTagName,
        prefix = prefs.erasePrefix,
        prefixText = prefs.erasePrefixText,
        archive = prefs.eraseArchive,
    )

    fun setOptions(o: EraseOptions) {
        prefs.eraseReplace = o.replace
        prefs.eraseReplaceUrl = o.replaceUrl
        prefs.eraseUnmark = o.unmark
        prefs.eraseSold = o.sold
        prefs.eraseSoldTo = o.soldTo
        prefs.eraseAddTag = o.addTag
        prefs.eraseTagName = o.tagName
        prefs.erasePrefix = o.prefix
        prefs.erasePrefixText = o.prefixText
        prefs.eraseArchive = o.archive
        _ui.update { it.copy(options = o) }
    }

    fun setArmed(on: Boolean) {
        _ui.update { it.copy(armed = on) }
        say(
            if (on) "Erasing is on. Every tag you tap is wiped." else "Erasing is off. Tapping a tag just shows what it holds.",
            if (on) MessageKind.WARNING else MessageKind.INFO,
        )
    }

    /** The screen is going away: erasing switches off, so coming back is safe. */
    fun disarm() = _ui.update { it.copy(armed = false, message = null) }

    fun clearList() = _ui.update { it.copy(erased = emptyList()) }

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
        val index = app.store.view.value?.index
        val entryId = snap.url?.let { app.homebox.parseEntityUrl(it)?.second }
        val node = entryId?.let { index?.get(it) }
        val name = node?.name ?: entryId?.let { "a Homebox entry not in the saved data" }
        val what = when {
            name != null -> name
            snap.isEmpty -> "nothing"
            snap.url != null -> snap.url
            else -> "${snap.recordCount} record(s)"
        }

        val s = _ui.value
        if (!s.armed) {
            app.feedback.warning()
            say("That tag holds $what. Turn on \"Erase tags I tap\" to erase it.", MessageKind.INFO)
            return
        }
        val o = s.options
        val replacement = o.replaceUrl.trim().takeIf { o.replace && it.isNotEmpty() }
        val alreadyDone = if (replacement == null) snap.isEmpty else snap.url == replacement && snap.recordCount == 1
        if (alreadyDone) {
            app.feedback.warning()
            say("That tag is already erased.", MessageKind.INFO)
            return
        }
        if (snap.isNdef && !snap.isWritable) {
            app.feedback.error()
            say("That tag ($what) is locked, so it can't be erased.", MessageKind.ERROR)
            return
        }
        try {
            NfcTags.erase(tag, replacement)
        } catch (e: TagException) {
            app.feedback.error()
            say("Couldn't erase it: ${e.message}", MessageKind.ERROR)
            return
        }
        app.feedback.success()

        val homeboxNote = entryId?.let { queueHomebox(it, name!!, uid, o) }
        val entry = ErasedTag(
            key = keys.incrementAndGet(),
            uid = uid,
            name = name,
            path = node?.let { index?.containerPath(it.id) }?.ifBlank { null },
            other = if (entryId == null) (if (snap.url != null) "Link: ${snap.url}" else "$what") else null,
            homebox = homeboxNote,
        )
        _ui.update { it.copy(erased = listOf(entry) + it.erased) }
        say(
            "✓ Erased ${if (entryId != null) "the tag for $name" else "a tag that held $what"}" +
                (replacement?.let { ", and wrote a link to $it" } ?: "") + "." +
                (homeboxNote?.let { " Homebox: $it." } ?: ""),
            MessageKind.SUCCESS,
        )
    }

    /** Queues the chosen Homebox updates for the entry whose tag was erased. Returns a short summary, or null. */
    private fun queueHomebox(id: String, name: String, uid: String, o: EraseOptions): String? {
        val store = app.store
        val nfcTag = prefs.nfcTagName.trim().ifBlank { null }
        val nfcField = prefs.nfcFieldName.trim().ifBlank { null }
        val soldTo = o.soldTo.trim().takeIf { o.sold }?.ifBlank { "Given away" }
        val addTag = o.tagName.trim().takeIf { o.addTag && it.isNotEmpty() }
        val prefix = o.prefixText.takeIf { o.prefix && it.isNotBlank() }
        val change = store.newChange(
            entityId = id,
            entityName = name,
            summary = "Tag erased",
            addTag = addTag,
            removeTag = nfcTag?.takeIf { o.unmark },
            // Only clears the field while it still names this tag.
            clearFieldsIf = if (o.unmark && nfcField != null) mapOf(nfcField to uid) else emptyMap(),
            namePrefix = prefix,
            archive = o.archive,
            soldTo = soldTo,
            soldDate = soldTo?.let { LocalDate.now().toString() },
        )
        if (change.isEmpty) return null
        store.enqueue(change)
        return buildList {
            if (o.unmark && (nfcTag != null || nfcField != null)) add("unmarked as tagged")
            soldTo?.let { add("sold to \"$it\"") }
            addTag?.let { add("tagged \"$it\"") }
            prefix?.let { add("renamed \"${it}$name\"") }
            if (o.archive) add("archived")
        }.joinToString(", ").ifBlank { null }
    }

    /** A plain-text list of what was erased, to share. */
    fun report(): String? {
        val list = _ui.value.erased
        if (list.isEmpty()) return null
        return buildString {
            appendLine("NFC tags erased on ${LocalDate.now()} (${list.size}):")
            for (e in list.asReversed()) {
                when {
                    e.name != null -> appendLine("- ${e.name}" + (e.path?.let { " ($it)" } ?: ""))
                    else -> appendLine("- Other tag ${e.uid}: ${e.other}")
                }
            }
        }.trimEnd()
    }

    private fun say(message: String, kind: MessageKind) = _ui.update { it.copy(message = message, messageKind = kind) }
}
