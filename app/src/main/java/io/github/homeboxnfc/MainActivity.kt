package io.github.homeboxnfc

import android.content.Intent
import android.content.pm.ActivityInfo
import android.nfc.NfcAdapter
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.github.homeboxnfc.nfc.TagBus
import io.github.homeboxnfc.ui.App
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private var nfc: NfcAdapter? = null

    /** Screen asked for by a home-screen shortcut (see publishShortcuts), until the UI opens it. */
    private val openRequest = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyOrientation()
        nfc = NfcAdapter.getDefaultAdapter(this)
        // Only on a fresh start: after a rotation or process restore, the app is already on a screen.
        if (savedInstanceState == null) openRequest.value = intent?.getStringExtra(EXTRA_SCREEN)
        publishShortcuts()
        setContent { App(activity = this, nfcAdapter = nfc, openRequest = openRequest) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_SCREEN)?.let { openRequest.value = it }
    }

    /**
     * Long-press shortcuts on the app icon. Made here rather than in XML so they always point at
     * this build's package, whatever its application id.
     */
    private fun publishShortcuts() {
        val shortcuts = listOf(
            Triple("inventory", "INVENTORY", R.string.shortcut_inventory) to R.drawable.shortcut_inventory,
            Triple("batch", "BATCH", R.string.shortcut_batch) to R.drawable.shortcut_batch,
            Triple("add", "ADD", R.string.shortcut_add) to R.drawable.shortcut_add,
            Triple("find", "FIND", R.string.shortcut_find) to R.drawable.shortcut_find,
        ).map { (s, icon) ->
            val (id, screen, label) = s
            ShortcutInfoCompat.Builder(this, id)
                .setShortLabel(getString(label))
                .setIcon(IconCompat.createWithResource(this, icon))
                .setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(EXTRA_SCREEN, screen))
                .build()
        }
        runCatching { ShortcutManagerCompat.setDynamicShortcuts(this, shortcuts) }
    }

    companion object {
        const val EXTRA_SCREEN = "screen"
    }

    override fun onResume() {
        super.onResume()
        val store = (application as HomeboxNfcApplication).store
        if (store.hasPending) store.syncSoon()
        // Reader mode: while the app is in front, tags come straight to us instead of
        // the system opening them (which would launch Chrome mid-batch).
        val extras = Bundle().apply { putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250) }
        nfc?.enableReaderMode(
            this,
            { tag -> TagBus.dispatch(tag) },
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
                NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V,
            extras,
        )
    }

    /** Portrait only if the "Keep the screen upright" setting is on; otherwise follow the phone. */
    fun applyOrientation() {
        val lock = (application as HomeboxNfcApplication).prefs.lockPortrait
        requestedOrientation = if (lock) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    override fun onPause() {
        super.onPause()
        nfc?.disableReaderMode(this)
    }
}
