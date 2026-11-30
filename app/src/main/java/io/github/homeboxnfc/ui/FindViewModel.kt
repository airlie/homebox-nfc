package io.github.homeboxnfc.ui

import android.app.Application
import android.nfc.Tag
import androidx.lifecycle.AndroidViewModel
import io.github.homeboxnfc.HomeboxNfcApplication
import io.github.homeboxnfc.SpeakMode
import io.github.homeboxnfc.nfc.TagException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class FindUi(
    val query: String = "",
    val target: EntryOption? = null,
    val found: Boolean = false,
    val message: String? = null,
    val messageKind: MessageKind = MessageKind.INFO,
)

/**
 * Find: pick what you're looking for, then tap tags until the phone says "Found it".
 * Scanning a box or location that holds it says so too. Tags are only read, never changed.
 */
class FindViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as HomeboxNfcApplication

    private val _ui = MutableStateFlow(FindUi())
    val ui: StateFlow<FindUi> = _ui.asStateFlow()

    init {
        app.store.refreshIfOlderThan(60_000)
    }

    fun setQuery(q: String) = _ui.update { it.copy(query = q) }

    /** Entries matching the query. Tagged ones first, since only they can be found by tapping. */
    fun search(query: String): List<EntryOption> {
        val view = app.store.view.value ?: return emptyList()
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return view.index.all.asSequence()
            .filter { it.name.contains(q, ignoreCase = true) }
            .map { EntryOption(it.id, it.name, view.index.containerPath(it.id), it.isLocation, it.id in view.taggedIds) }
            .sortedWith(compareBy<EntryOption>({ !it.tagged }, { !it.name.startsWith(q, ignoreCase = true) }, { it.name.lowercase() }))
            .take(100)
            .toList()
    }

    fun select(option: EntryOption?) {
        _ui.update {
            it.copy(
                target = option,
                found = false,
                message = option?.let { o ->
                    "Tap tags to find ${o.name}." + if (!o.tagged) " Homebox doesn't list it as tagged, so it may not have a tag." else ""
                },
                messageKind = MessageKind.INFO,
            )
        }
    }

    /** Called on the NFC thread. */
    fun onTag(tag: Tag) {
        val read = try {
            readTag(app, tag, fix = false)
        } catch (e: TagException) {
            app.feedback.error()
            say(e.message.orEmpty(), MessageKind.ERROR)
            return
        }
        val index = app.store.view.value?.index
        val id = read.url?.let { app.store.parseTagUrl(it)?.second }
        val name = id?.let { index?.get(it)?.name }
        // An item added offline may have been created since it was picked: use its real ID.
        val target = _ui.value.target?.let { it.copy(id = app.store.realId(it.id)) }

        if (target == null) {
            say(
                (if (name != null) "That's the tag for $name." else "That tag isn't for anything in Homebox.") +
                    " Search for what you're looking for first.",
                MessageKind.INFO,
            )
            return
        }
        // The card shows "Found" only while the last tag tapped was the one.
        _ui.update { it.copy(found = id == target.id) }
        when {
            id == null -> {
                app.feedback.warning()
                say("Not a Homebox tag. Keep looking for ${target.name}.", MessageKind.WARNING)
                speak("No")
            }
            id == target.id -> {
                app.feedback.success()
                say("✓ Found it: ${target.name}.", MessageKind.SUCCESS)
                speak("Found it")
            }
            index != null && index.isWithin(target.id, id) -> {
                app.feedback.success()
                say("It's in here: ${target.name} is inside ${name ?: "this one"}.", MessageKind.SUCCESS)
                speak("It's in here")
            }
            index != null && index.isWithin(id, target.id) -> {
                app.feedback.warning()
                say("Close: that's ${name ?: "something"}, which is inside ${target.name}.", MessageKind.WARNING)
                speak("Close")
            }
            else -> {
                app.feedback.warning()
                say("No. That's ${name ?: "another Homebox entry"}.", MessageKind.WARNING)
                speak("No")
            }
        }
    }

    private fun speak(phrase: String) = app.speaker.speakPhrase(SpeakMode.FIND, phrase)

    private fun say(message: String, kind: MessageKind) = _ui.update { it.copy(message = message, messageKind = kind) }
}
