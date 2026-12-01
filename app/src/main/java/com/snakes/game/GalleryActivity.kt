package com.snakes.game

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.InputType
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.crypto.SecretKey

sealed class Entry {
    class Folder(val folder: VaultFolder, val count: Int) : Entry()
    class Media(val item: VaultItem) : Entry()
}

class GalleryActivity : SecureActivity() {
    private var data = VaultData(mutableListOf(), mutableListOf())
    private var currentFolder = "" // "" = main vault
    private val selected = mutableSetOf<String>()
    private val entries = mutableListOf<Entry>()

    private lateinit var adapter: VaultAdapter
    private lateinit var toolbar: MaterialToolbar
    private lateinit var empty: TextView
    private lateinit var progress: View
    private lateinit var progressText: TextView
    private lateinit var fab: ExtendedFloatingActionButton
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private var busy = false // importing or restoring

    private val pickMedia = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode != RESULT_OK) return@registerForActivityResult
        val uris = res.data?.let {
            IntentCompat.getParcelableArrayListExtra(it, MediaPickerActivity.EXTRA_URIS, Uri::class.java)
        }
        if (!uris.isNullOrEmpty()) importAll(uris)
    }

    private val deleteOriginals =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
            Session.suppressLock = false
            toast(
                if (res.resultCode == RESULT_OK) "Originals deleted from your phone"
                else "Originals were kept on your phone"
            )
        }

    private var pendingBackupPassword: CharArray? = null

    private val createBackup =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            Session.suppressLock = false
            val pw = pendingBackupPassword
            pendingBackupPassword = null
            if (uri != null && pw != null) runBackup(uri, pw)
        }

    private val openBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        Session.suppressLock = false
        if (uri != null) askRestorePassword(uri)
    }

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = navigateUp()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (redirectIfLocked()) return
        setContentView(R.layout.activity_gallery)

        toolbar = findViewById(R.id.toolbar)
        toolbar.inflateMenu(R.menu.gallery)
        toolbar.setOnMenuItemClickListener { onMenu(it.itemId) }
        toolbar.setNavigationOnClickListener { navigateUp() }

        empty = findViewById(R.id.empty)
        progress = findViewById(R.id.progress)
        progressText = findViewById(R.id.progressText)
        fab = findViewById(R.id.add)

        val grid = findViewById<RecyclerView>(R.id.grid)
        grid.layoutManager = GridLayoutManager(this, 3)
        adapter = VaultAdapter(this, entries, selected, ::onEntryClick, ::onEntryLongClick)
        grid.adapter = adapter

        fab.setOnClickListener {
            if (!busy) pickMedia.launch(Intent(this, MediaPickerActivity::class.java))
        }
        onBackPressedDispatcher.addCallback(this, back)
        updateToolbar()
    }

    override fun onStart() {
        super.onStart()
        if (Session.isUnlocked && !isFinishing) reload()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
        if (::adapter.isInitialized) adapter.shutdown()
        // Leaving the vault (back to the game) always locks it.
        if (isFinishing && !isChangingConfigurations) Session.lock(this)
    }

    // ---------- data ----------
    private fun reload() {
        val k = key ?: return
        worker.execute {
            val r = runCatching { VaultStore.load(this, k) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                r.onSuccess { data = it }.onFailure { toast("Couldn't open the vault: ${it.message}") }
                if (currentFolder.isNotEmpty() && data.folders.none { it.id == currentFolder }) currentFolder = ""
                selected.retainAll(data.items.map { it.id }.toSet())
                rebuild()
            }
        }
    }

    private fun rebuild() {
        entries.clear()
        if (currentFolder.isEmpty()) {
            data.folders.sortedBy { it.name.lowercase() }.forEach { f ->
                entries.add(Entry.Folder(f, data.items.count { it.folder == f.id }))
            }
        }
        data.items.filter { it.folder == currentFolder }.forEach { entries.add(Entry.Media(it)) }
        adapter.notifyDataSetChanged()
        empty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        empty.text = if (currentFolder.isEmpty())
            "Your vault is empty.\nTap + Hide to move photos and videos in."
        else
            "This folder is empty.\nTap + Hide to move photos and videos into it,\nor select items elsewhere and tap Move."
        updateToolbar()
    }

    /** Runs a change on the background thread, then refreshes. */
    private fun change(work: (SecretKey) -> Unit, after: () -> Unit = {}) {
        val k = key ?: return
        worker.execute {
            val r = runCatching { work(k) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                r.onFailure { toast("Something went wrong: ${it.message}") }
                if (r.isSuccess) after()
                reload()
            }
        }
    }

    // ---------- toolbar / navigation ----------
    private fun folderName(): String? = data.folders.firstOrNull { it.id == currentFolder }?.name

    private fun updateToolbar() {
        val selecting = selected.isNotEmpty()
        val inFolder = folderName() != null
        toolbar.title = when {
            selecting -> "${selected.size} selected"
            inFolder -> folderName()
            else -> "Vault"
        }
        toolbar.navigationIcon =
            if (selecting || inFolder) ContextCompat.getDrawable(this, R.drawable.ic_back) else null
        val m = toolbar.menu
        m.findItem(R.id.action_unhide_selected).isVisible = selecting
        m.findItem(R.id.action_unhide_folder).isVisible = !selecting && inFolder
        m.findItem(R.id.action_move).isVisible = selecting
        m.findItem(R.id.action_delete_selected).isVisible = selecting
        m.findItem(R.id.action_select_all).isVisible = selecting
        m.findItem(R.id.action_slideshow).isVisible =
            !selecting && data.items.any { it.folder == currentFolder && !it.isVideo }
        m.findItem(R.id.action_new_folder).isVisible = !selecting && !inFolder
        m.findItem(R.id.action_rename_folder).isVisible = !selecting && inFolder
        m.findItem(R.id.action_delete_folder).isVisible = !selecting && inFolder
        m.findItem(R.id.action_lock).isVisible = !selecting
        m.findItem(R.id.action_settings).isVisible = !selecting
        m.findItem(R.id.action_backup).isVisible = !selecting && !isDecoy
        m.findItem(R.id.action_restore).isVisible = !selecting && !isDecoy
        m.findItem(R.id.action_about).isVisible = !selecting
        fab.visibility = if (selecting) View.GONE else View.VISIBLE
        back.isEnabled = selecting || inFolder
    }

    private fun navigateUp() {
        if (selected.isNotEmpty()) {
            selected.clear()
            adapter.notifyDataSetChanged()
            updateToolbar()
        } else if (currentFolder.isNotEmpty()) {
            currentFolder = ""
            rebuild()
        }
    }

    private fun onMenu(id: Int): Boolean {
        when (id) {
            R.id.action_lock -> Session.lock(this) // closes the vault; the game is underneath
            R.id.action_settings -> settingsDialog()
            R.id.action_backup -> startBackup()
            R.id.action_restore -> startRestore()
            R.id.action_about -> aboutDialog()
            R.id.action_new_folder -> Dialogs.askText(this, "New folder", "") { name ->
                change({ k -> VaultStore.createFolder(this, k, name) })
            }
            R.id.action_rename_folder -> data.folders.firstOrNull { it.id == currentFolder }?.let { renameFolder(it) }
            R.id.action_delete_folder -> data.folders.firstOrNull { it.id == currentFolder }?.let { deleteFolder(it) }
            R.id.action_select_all -> {
                entries.forEach { if (it is Entry.Media) selected.add(it.item.id) }
                adapter.notifyDataSetChanged()
                updateToolbar()
            }
            R.id.action_slideshow -> startSlideshow(currentFolder)
            R.id.action_unhide_selected -> {
                val ids = selected.toSet()
                unhide(data.items.filter { it.id in ids }, folderToRemove = null)
            }
            R.id.action_unhide_folder -> data.folders.firstOrNull { it.id == currentFolder }?.let { unhideFolder(it) }
            R.id.action_move -> moveSelected()
            R.id.action_delete_selected -> deleteSelected()
            else -> return false
        }
        return true
    }

    // ---------- taps ----------
    private fun onEntryClick(e: Entry) {
        when (e) {
            is Entry.Folder -> if (selected.isEmpty()) {
                currentFolder = e.folder.id
                rebuild()
            }
            is Entry.Media -> if (selected.isNotEmpty()) {
                toggle(e.item.id)
            } else {
                startActivity(Intent(this, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_ID, e.item.id))
            }
        }
    }

    private fun onEntryLongClick(e: Entry) {
        when (e) {
            is Entry.Media -> toggle(e.item.id)
            is Entry.Folder -> if (selected.isEmpty()) folderOptions(e.folder)
        }
    }

    private fun toggle(id: String) {
        if (!selected.add(id)) selected.remove(id)
        adapter.notifyDataSetChanged()
        updateToolbar()
    }

    // ---------- folders ----------
    private fun folderOptions(f: VaultFolder) {
        MaterialAlertDialogBuilder(this)
            .setTitle(f.name)
            .setItems(arrayOf("Open", "Slideshow", "Unhide all", "Rename", "Delete")) { _, which ->
                when (which) {
                    0 -> { currentFolder = f.id; rebuild() }
                    1 -> startSlideshow(f.id)
                    2 -> unhideFolder(f)
                    3 -> renameFolder(f)
                    4 -> deleteFolder(f)
                }
            }
            .show()
    }

    private fun startSlideshow(folderId: String) {
        startActivity(Intent(this, SlideshowActivity::class.java).putExtra(SlideshowActivity.EXTRA_FOLDER, folderId))
    }

    private fun renameFolder(f: VaultFolder) {
        Dialogs.askText(this, "Rename folder", f.name) { name ->
            change({ k -> VaultStore.renameFolder(this, k, f.id, name) })
        }
    }

    private fun deleteFolder(f: VaultFolder) {
        val n = data.items.count { it.folder == f.id }
        val msg = if (n == 0) "Delete the empty folder \"${f.name}\"?"
                  else "Delete \"${f.name}\" AND the $n item(s) inside it forever? This can't be undone.\n\n" +
                       "(To keep them, open the folder, select them and Move them out first.)"
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete folder?")
            .setMessage(msg)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                change({ k -> VaultStore.deleteFolder(this, k, f.id) }) {
                    if (currentFolder == f.id) currentFolder = ""
                }
            }
            .show()
    }

    private fun moveSelected() {
        val ids = selected.toSet()
        Dialogs.pickFolder(this, data.folders, currentFolder) { folderId, newName ->
            change({ k -> VaultStore.moveItems(this, k, ids, folderId, newName) }) {
                selected.clear()
                toast(if (ids.size == 1) "Moved 1 item" else "Moved ${ids.size} items")
            }
        }
    }

    private fun deleteSelected() {
        val ids = selected.toSet()
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete forever?")
            .setMessage("${ids.size} item(s) will be permanently destroyed. This can't be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                change({ k -> VaultStore.deleteItems(this, k, ids) }) { selected.clear() }
            }
            .show()
    }

    // ---------- unhiding (restoring) ----------
    private fun unhideFolder(f: VaultFolder) {
        val items = data.items.filter { it.folder == f.id }
        if (items.isEmpty()) {
            toast("\"${f.name}\" is empty")
            return
        }
        unhide(items, folderToRemove = f)
    }

    /**
     * Saves normal copies back to the phone (Pictures/Snakes/<folder> and Movies/Snakes/<folder>),
     * then optionally removes them from the vault. If a whole folder is unhidden and removed,
     * the empty folder is deleted too.
     */
    private fun unhide(items: List<VaultItem>, folderToRemove: VaultFolder?) {
        if (items.isEmpty() || busy) return
        val what = if (items.size == 1) "1 item" else "${items.size} items"
        MaterialAlertDialogBuilder(this)
            .setTitle("Unhide $what?")
            .setMessage(
                "Normal copies will be saved to your phone in Pictures/Snakes and Movies/Snakes " +
                "(inside a sub-folder named after the vault folder).\n\n" +
                "Do you also want to remove them from the vault?"
            )
            .setPositiveButton("Unhide & remove") { _, _ -> runUnhide(items, true, folderToRemove) }
            .setNeutralButton("Unhide, keep copy here") { _, _ -> runUnhide(items, false, null) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runUnhide(items: List<VaultItem>, remove: Boolean, folderToRemove: VaultFolder?) {
        val k = key ?: return
        val folderNames = data.folders.associate { it.id to it.name }
        busy = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progress.visibility = View.VISIBLE
        progressText.text = "Unhiding 1 of ${items.size}…"
        worker.execute {
            val done = HashSet<String>()
            var failed = 0
            items.forEachIndexed { i, item ->
                runOnUiThread { progressText.text = "Unhiding ${i + 1} of ${items.size}…" }
                try {
                    VaultStore.export(this, k, item, folderNames[item.folder] ?: "")
                    done.add(item.id)
                } catch (e: Exception) {
                    failed++
                }
            }
            var removeError: String? = null
            if (remove && done.isNotEmpty()) {
                try {
                    VaultStore.deleteItems(this, k, done)
                    if (folderToRemove != null && failed == 0) VaultStore.deleteFolder(this, k, folderToRemove.id)
                } catch (e: Exception) {
                    removeError = e.message
                }
            }
            runOnUiThread {
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) return@runOnUiThread
                progress.visibility = View.GONE
                selected.clear()
                reload()
                toast(buildString {
                    append("${done.size} unhidden to Pictures/Snakes")
                    if (remove) append(" and removed from the vault")
                    if (failed > 0) append(". $failed failed and stayed in the vault")
                    if (removeError != null) append(". Couldn't remove from vault: $removeError")
                })
            }
        }
    }

    // ---------- importing ----------
    private fun importAll(uris: List<Uri>) {
        val k = key ?: return
        val target = currentFolder
        busy = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progress.visibility = View.VISIBLE
        progressText.text = "Hiding 1 of ${uris.size}…"
        worker.execute {
            val done = ArrayList<Uri>()
            var failed = 0
            uris.forEachIndexed { i, uri ->
                runOnUiThread { progressText.text = "Hiding ${i + 1} of ${uris.size}…" }
                try {
                    VaultStore.importUri(this, k, uri, target)
                    done.add(uri)
                } catch (e: Exception) {
                    failed++
                }
            }
            runOnUiThread {
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) return@runOnUiThread
                progress.visibility = View.GONE
                reload()
                toast(buildString {
                    append("${done.size} hidden in the vault")
                    if (failed > 0) append(" ($failed couldn't be read and were left alone)")
                })
                if (done.isNotEmpty()) requestDeleteOriginals(done)
            }
        }
    }

    /** Android shows one "Allow Snakes to delete these?" prompt for the whole batch. */
    private fun requestDeleteOriginals(uris: List<Uri>) {
        try {
            val pending = MediaStore.createDeleteRequest(contentResolver, uris)
            Session.suppressLock = true
            deleteOriginals.launch(IntentSenderRequest.Builder(pending.intentSender).build())
        } catch (e: Exception) {
            Session.suppressLock = false
            toast("Couldn't delete the originals: ${e.message}")
        }
    }

    // ---------- settings ----------
    private val isDecoy: Boolean get() = Session.profile == Profile.DECOY

    private fun settingsDialog() {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun add(label: String, action: () -> Unit) {
            labels.add(label)
            actions.add(action)
        }
        add("Change PIN") { changePinDialog() }
        add("Lock when phone is put face-down: " + if (Prefs.faceDownLock(this)) "ON" else "OFF") {
            val on = !Prefs.faceDownLock(this)
            Prefs.setFaceDownLock(this, on)
            restartFaceDownWatch()
            toast(if (on) "Vault will lock when you put the phone face-down" else "Face-down lock is off")
        }
        if (!isDecoy) {
            add("Fingerprint unlock: " + if (KeyManager.bioEnabled(this)) "ON" else "OFF") { toggleFingerprint() }
            add("Secret move: eat ${Prefs.secretApples(this)} apples, then hit your tail") { secretDialog() }
            add("Decoy PIN: " + if (KeyManager.isSetUp(this, Profile.DECOY)) "SET" else "not set") { decoyDialog() }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Settings")
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("Close", null)
            .show()
    }

    /** A dialog with one or more hidden-text fields (numeric for PINs). */
    private fun askSecrets(
        title: String,
        message: String?,
        hints: List<String>,
        numeric: Boolean,
        positive: String,
        onOk: (List<String>) -> Unit,
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val fields = hints.map { h ->
            EditText(this).apply {
                hint = h
                inputType = if (numeric) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }.also { box.addView(it) }
        }
        val b = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(positive) { _, _ -> onOk(fields.map { it.text.toString() }) }
        if (message != null) b.setMessage(message)
        b.show()
    }

    private fun changePinDialog() {
        askSecrets(
            "Change PIN", null,
            listOf("Current PIN", "New PIN (${KeyManager.MIN_PIN}+ digits)", "New PIN again"),
            numeric = true, positive = "Change",
        ) { (a, b, c) ->
            if (b.length < KeyManager.MIN_PIN || b != c) {
                toast("New PINs must match and be at least ${KeyManager.MIN_PIN} digits")
                return@askSecrets
            }
            val p = Session.profile
            val other = if (p == Profile.MAIN) Profile.DECOY else Profile.MAIN
            toast("Changing PIN…")
            worker.execute {
                val clash = KeyManager.isSetUp(this, other) &&
                    runCatching { KeyManager.unlock(this, b.toCharArray(), other) }.getOrNull() != null
                val ok = !clash &&
                    runCatching { KeyManager.changePin(this, a.toCharArray(), b.toCharArray(), p) }.getOrDefault(false)
                runOnUiThread {
                    toast(
                        when {
                            clash -> "That PIN can't be used. Pick a different one."
                            ok -> "PIN changed"
                            else -> "Current PIN was wrong"
                        }
                    )
                }
            }
        }
    }

    private fun toggleFingerprint() {
        if (KeyManager.bioEnabled(this)) {
            KeyManager.bioDisable(this)
            toast("Fingerprint unlock is off")
            return
        }
        val can = BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        if (can != BiometricManager.BIOMETRIC_SUCCESS) {
            toast("Set up a fingerprint in your phone's Settings first")
            return
        }
        val k = key ?: return
        val cipher = try {
            KeyManager.bioEncryptCipher()
        } catch (e: Exception) {
            toast("Fingerprint unlock isn't available: ${e.message}")
            return
        }
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val c = result.cryptoObject?.cipher ?: return
                    runCatching { KeyManager.bioSave(this@GalleryActivity, c, k) }
                        .onSuccess {
                            toast("Fingerprint unlock is on. You still need the secret move to reach the unlock screen.")
                        }
                        .onFailure { e -> toast("Couldn't turn it on: ${e.message}") }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    toast("Fingerprint unlock not turned on ($errString)")
                }
            })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Turn on fingerprint unlock")
            .setNegativeButtonText("Cancel")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    private fun secretDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(Prefs.secretApples(this@GalleryActivity).toString())
            hint = "Number of apples"
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Secret move")
            .setMessage("To open the vault from the game: eat exactly this many apples, then crash into your own tail. (2 to 60)")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val n = input.text.toString().toIntOrNull()
                if (n == null || n !in 2..60) {
                    toast("Pick a number from 2 to 60")
                } else {
                    Prefs.setSecretApples(this, n)
                    toast("From now on: eat $n apples, then crash into your tail")
                }
            }
            .show()
    }

    private fun decoyDialog() {
        if (KeyManager.isSetUp(this, Profile.DECOY)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Decoy PIN")
                .setItems(arrayOf("Replace decoy PIN (empties the decoy vault)", "Remove decoy vault")) { _, which ->
                    if (which == 0) setDecoyPin() else {
                        worker.execute {
                            KeyManager.removeDecoy(this)
                            VaultStore.wipeDecoy(this)
                            runOnUiThread { toast("Decoy vault removed") }
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            setDecoyPin()
        }
    }

    private fun setDecoyPin() {
        askSecrets(
            "Set a decoy PIN",
            "Entering this PIN instead of your real one opens a separate, harmless vault. " +
                "Unlock with it once and add a few ordinary photos so it looks real.",
            listOf("Decoy PIN (${KeyManager.MIN_PIN}+ digits)", "Decoy PIN again"),
            numeric = true, positive = "Set",
        ) { (a, b) ->
            if (a.length < KeyManager.MIN_PIN || a != b) {
                toast("PINs must match and be at least ${KeyManager.MIN_PIN} digits")
                return@askSecrets
            }
            toast("Setting decoy PIN…")
            worker.execute {
                val isReal = runCatching { KeyManager.unlock(this, a.toCharArray(), Profile.MAIN) }.getOrNull() != null
                if (!isReal) {
                    KeyManager.removeDecoy(this)
                    VaultStore.wipeDecoy(this)
                    KeyManager.create(this, a.toCharArray(), Profile.DECOY)
                }
                runOnUiThread {
                    toast(if (isReal) "That's your real PIN. Pick a different decoy PIN." else "Decoy PIN set")
                }
            }
        }
    }

    // ---------- backup / restore ----------
    private fun startBackup() {
        if (data.items.isEmpty()) {
            toast("The vault is empty. Nothing to back up yet.")
            return
        }
        askSecrets(
            "Back up vault",
            "Choose a backup password (${Backup.MIN_PASSWORD}+ characters). The backup file can only be opened " +
                "with it, on any phone. If you forget it, the backup is useless.",
            listOf("Backup password", "Backup password again"),
            numeric = false, positive = "Next",
        ) { (a, b) ->
            if (a.length < Backup.MIN_PASSWORD || a != b) {
                toast("Passwords must match and be at least ${Backup.MIN_PASSWORD} characters")
                return@askSecrets
            }
            pendingBackupPassword = a.toCharArray()
            Session.suppressLock = true // the save screen briefly leaves the app
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            createBackup.launch("snakes-backup-$date.snk")
        }
    }

    private fun runBackup(uri: Uri, password: CharArray) {
        val k = key ?: return
        busy = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progress.visibility = View.VISIBLE
        progressText.text = "Backing up…"
        worker.execute {
            val r = runCatching {
                val raw = contentResolver.openOutputStream(uri, "w") ?: throw IOException("Couldn't create the file")
                try {
                    Backup.write(this, k, password, raw.buffered(1 shl 20)) { done, total ->
                        runOnUiThread { progressText.text = "Backing up $done of $total…" }
                    }
                } catch (e: Exception) {
                    runCatching { raw.close() }
                    runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                    throw e
                }
            }
            password.fill(' ')
            runOnUiThread {
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) return@runOnUiThread
                progress.visibility = View.GONE
                r.onSuccess {
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Backup saved")
                        .setMessage(
                            "Keep the file somewhere safe (Google Drive or a computer) and remember the password.\n\n" +
                            "To restore: install Snakes, open the vault, then ⋮ → Restore from backup."
                        )
                        .setPositiveButton("OK", null)
                        .show()
                }.onFailure { toast("Backup failed: ${it.message}") }
            }
        }
    }

    private fun startRestore() {
        Session.suppressLock = true // the file picker briefly leaves the app
        openBackup.launch(arrayOf("*/*"))
    }

    private fun askRestorePassword(uri: Uri) {
        askSecrets("Restore from backup", "Enter the backup password.", listOf("Backup password"), numeric = false, positive = "Restore") { (pw) ->
            runRestore(uri, pw.toCharArray())
        }
    }

    private fun runRestore(uri: Uri, password: CharArray) {
        val k = key ?: return
        busy = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progress.visibility = View.VISIBLE
        progressText.text = "Checking password…"
        worker.execute {
            val r = runCatching {
                val input = contentResolver.openInputStream(uri) ?: throw IOException("Couldn't open the file")
                input.use {
                    Backup.restore(this, k, password, it.buffered(1 shl 20)) { n ->
                        runOnUiThread { progressText.text = "Restored $n…" }
                    }
                }
            }
            password.fill(' ')
            runOnUiThread {
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) return@runOnUiThread
                progress.visibility = View.GONE
                reload()
                r.onSuccess { n ->
                    toast(if (n == 0) "Nothing new to restore. Everything in the backup is already here." else "Restored $n item(s)")
                }.onFailure { e ->
                    toast(if (e is WrongBackupPasswordException) "Wrong backup password" else "Restore failed: ${e.message}")
                }
            }
        }
    }

    private fun aboutDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("How it keeps things safe")
            .setMessage(
                "• Every photo and video is encrypted with AES-256 the moment it's added.\n" +
                "• After hiding, Android asks to delete the originals from your phone.\n" +
                "• The key is locked by your PIN AND by this phone's secure hardware.\n" +
                "• The vault locks itself when you leave it, the screen turns off, or (if on) you put the phone face-down.\n" +
                "• Screenshots and the recent-apps preview are blocked.\n" +
                "• Nothing is uploaded anywhere unless you save a backup yourself. Backups are encrypted with their own password.\n" +
                "• From the outside it's just a Snake game. To get in: eat exactly ${Prefs.secretApples(this)} apples, " +
                "then crash into your own tail.\n\n" +
                "Tips: swipe between photos in the viewer and pinch to zoom. Long-press items to select several, " +
                "then Unhide, Move or Delete. Long-press a folder for slideshow, unhide all, rename or delete.\n\n" +
                "Important: if you forget your PIN or uninstall the app, the vault is gone for good. " +
                "Make a backup (⋮ → Back up vault) so you can always get it back."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

class VaultAdapter(
    private val ctx: Context,
    private val entries: List<Entry>,
    private val selected: Set<String>,
    private val onClick: (Entry) -> Unit,
    private val onLongClick: (Entry) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    class MediaVH(v: View) : RecyclerView.ViewHolder(v) {
        val img: ImageView = v.findViewById(R.id.thumb)
        val badge: View = v.findViewById(R.id.videoBadge)
        val check: View = v.findViewById(R.id.check)
        var boundId: String? = null
    }

    class FolderVH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.folderName)
        val count: TextView = v.findViewById(R.id.folderCount)
    }

    override fun getItemViewType(position: Int): Int = if (entries[position] is Entry.Folder) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return if (viewType == 0) FolderVH(inf.inflate(R.layout.item_folder, parent, false))
               else MediaVH(inf.inflate(R.layout.item_thumb, parent, false))
    }

    override fun getItemCount(): Int = entries.size

    override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
        val e = entries[position]
        h.itemView.setOnClickListener { onClick(e) }
        h.itemView.setOnLongClickListener { onLongClick(e); true }
        when (e) {
            is Entry.Folder -> {
                val fh = h as FolderVH
                fh.name.text = e.folder.name
                fh.count.text = if (e.count == 1) "1 item" else "${e.count} items"
            }
            is Entry.Media -> bindMedia(h as MediaVH, e.item)
        }
    }

    private fun bindMedia(h: MediaVH, item: VaultItem) {
        h.boundId = item.id
        h.badge.visibility = if (item.isVideo) View.VISIBLE else View.GONE
        h.check.visibility = if (item.id in selected) View.VISIBLE else View.GONE

        val cached = cache.get(item.id)
        if (cached != null) {
            h.img.setImageBitmap(cached)
            return
        }
        h.img.setImageResource(R.drawable.thumb_placeholder)
        val k = Session.dataKey ?: return
        pool.execute {
            val bmp = runCatching { VaultStore.loadThumb(ctx, k, item) }.getOrNull()
            main.post {
                if (bmp != null) {
                    cache.put(item.id, bmp)
                    if (h.boundId == item.id) h.img.setImageBitmap(bmp)
                } else if (h.boundId == item.id) {
                    h.img.setImageResource(R.drawable.ic_snake)
                }
            }
        }
    }

    fun shutdown() {
        pool.shutdownNow()
        cache.evictAll()
    }
}
