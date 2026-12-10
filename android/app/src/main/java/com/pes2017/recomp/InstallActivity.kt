package com.pes2017.recomp

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import java.io.File
import kotlin.concurrent.thread

/**
 * Copying the player's own copy of the game into the app's storage.
 *
 * The work is the runtime's (runtime/install/install.cpp): it reads a disc image or a folder and
 * copies everything the game needs, and can be interrupted and carried on later. This screen is
 * three ways to name the source and a progress bar:
 *
 *   Extracted folder  one folder with the game's files (both discs merged). Read through the system
 *                     folder picker, so it needs no permission; its files are copied straight into the
 *                     game folder.
 *   Disc 1           the Installation Disc, chosen first.
 *   Disc 2           the Game Disc, chosen second.
 *                     Both are required for a disc install; their files are copied in order into
 *                     the same game folder. An already-merged extracted folder is the third option.
 */
class InstallActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var progress: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var begin: Button
    private lateinit var cancel: Button
    private lateinit var cardFolder: View
    private lateinit var cardDisc1: View
    private lateinit var cardDisc2: View
    private lateinit var disc1Status: TextView
    private lateinit var disc2Status: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val discs = arrayOfNulls<String>(2)
    private var browsingDisc = 0
    private val required get() = intent.getBooleanExtra(EXTRA_REQUIRED, false)

    @Volatile
    private var running = false

    @Volatile
    private var copying = false

    @Volatile
    private var activeCopyStream: java.io.InputStream? = null

    @Volatile
    private var label = ""

    private val values = LongArray(2)

    private val browse = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val path = result.data?.getStringExtra(FileBrowserActivity.EXTRA_PATH)
            ?: return@registerForActivityResult
        setDisc(browsingDisc, path)
    }

    private val tree = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> if (uri != null) importTree(uri) }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val file = NativeBridge.nativeInstallProgress(values)
            val done = values[0]
            val total = values[1]
            val percent = if (total > 0) ((done * 100) / total).toInt() else 0
            progress.progress = if (total > 0) ((done * 1000) / total).toInt() else 0
            progressText.text = label + getString(R.string.installing, file, percent)
            handler.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_install)
        // BACK on the strip along the top; through the dispatcher, so the install's "stop copying?" applies.
        findViewById<View>(R.id.back_button).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        // Opened because there is no game yet: no menu to go back to until it is installed.
        if (required) (findViewById<View>(R.id.back_button).parent as View).visibility = View.GONE
        prefs = Prefs(this)
        title = getString(R.string.wd_install_title)

        progress = findViewById(R.id.progress)
        progressText = findViewById(R.id.progress_text)
        begin = findViewById(R.id.begin)
        cancel = findViewById(R.id.cancel)
        cardFolder = findViewById(R.id.card_folder)
        cardDisc1 = findViewById(R.id.card_disc1)
        cardDisc2 = findViewById(R.id.card_disc2)
        disc1Status = findViewById(R.id.disc1_status)
        disc2Status = findViewById(R.id.disc2_status)

        val warning = findViewById<TextView>(R.id.device_warning)
        val notes = deviceWarnings()
        warning.text = notes
        warning.visibility = if (notes.isEmpty()) View.GONE else View.VISIBLE

        showDisc(0)
        showDisc(1)
        refreshBegin()

        cardFolder.setOnClickListener { tree.launch(null) }
        cardDisc1.setOnClickListener { chooseDisc(0) }
        cardDisc2.setOnClickListener { chooseDisc(1) }
        begin.setOnClickListener { start() }
        cancel.setOnClickListener {
            if (running && NativeBridge.isLoaded()) NativeBridge.nativeCancelInstall()
            copying = false
            try { activeCopyStream?.close() } catch (_: Throwable) {}
            cancel.isEnabled = false
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!running && !copying) {
                    if (required) finishAffinity() else finish()
                    return
                }
                AlertDialog.Builder(this@InstallActivity)
                    .setMessage(R.string.install_running_warning)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.close) { _, _ ->
                        copying = false
                        try { activeCopyStream?.close() } catch (_: Throwable) {}
                        if (NativeBridge.isLoaded()) NativeBridge.nativeCancelInstall()
                    }
                    .show()
            }
        })

        // A folder the launcher could not run in place: copy its files in.
        intent.data?.let { uri ->
            if (intent.getStringExtra(EXTRA_INITIAL_PATH) == null) importTree(uri)
        }
        val initial = intent.getStringExtra(EXTRA_INITIAL_PATH)
        if (!initial.isNullOrEmpty() && File(initial).exists()) {
            setDisc(0, initial)
            if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) start()
        }
    }

    companion object {
        const val EXTRA_INITIAL_PATH = "initial_path"
        const val EXTRA_AUTO_START = "auto_start"
        const val EXTRA_REQUIRED = "required"
    }

    // ---- what the screen says -----------------------------------------------------

    /** Memory and Vulkan: said plainly, never a reason to refuse. */
    private fun deviceWarnings(): String {
        val notes = ArrayList<String>()
        try {
            val info = ActivityManager.MemoryInfo()
            (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
            // A "6 GB" phone reports about 5.5 GB of it.
            if (info.totalMem < 5_000_000_000L) {
                notes += getString(R.string.wd_warn_ram, android.text.format.Formatter.formatFileSize(this, info.totalMem))
            }
        } catch (_: Throwable) {
        }
        try {
            // 0x401000 is Vulkan 1.1.
            if (!packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x401000)) {
                notes += getString(R.string.wd_warn_vulkan)
            }
        } catch (_: Throwable) {
        }
        return notes.joinToString("\n")
    }

    private fun chooseDisc(index: Int) {
        browsingDisc = index
        browse.launch(Intent(this, FileBrowserActivity::class.java))
    }

    private fun setDisc(index: Int, path: String) {
        discs[index] = path
        showDisc(index)
        refreshBegin()
    }

    private fun showDisc(index: Int) {
        val view = if (index == 0) disc1Status else disc2Status
        val path = discs[index]
        view.text = if (path == null) getString(R.string.wd_disc_none)
        else getString(R.string.wd_disc_chosen, File(path).name)
    }

    private fun refreshBegin() {
        begin.isEnabled = !running && !copying && discs[0] != null && discs[1] != null && NativeBridge.isLoaded()
    }

    private fun setBusy(busy: Boolean) {
        val choosing = if (busy) View.GONE else View.VISIBLE
        for (view in listOf(cardFolder, cardDisc1, cardDisc2, begin)) view.visibility = choosing
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        cancel.visibility = if (busy) View.VISIBLE else View.GONE
        cancel.isEnabled = busy
        refreshBegin()
    }

    private fun message(text: String) {
        AlertDialog.Builder(this).setMessage(text).setPositiveButton(R.string.close, null).show()
    }

    private fun gameDirectory(): File {
        // The app's own external folder: no permission needed to write it, it survives an update, and it
        // goes when the app is uninstalled.
        val base = getExternalFilesDir(null) ?: filesDir
        return File(base, "game")
    }

    // ---- an extracted folder, through the system picker --------------------------------

    private class TreeFile(val path: String, val doc: DocumentFile)

    private fun collect(dir: DocumentFile, prefix: String, out: MutableList<TreeFile>, depth: Int) {
        if (depth > 12) return
        for (entry in dir.listFiles()) {
            val name = entry.name ?: continue
            if (entry.isDirectory) {
                // The Xbox 360 dashboard update some discs carry: nothing reads it.
                if (prefix.isEmpty() && name.equals("\$SystemUpdate", ignoreCase = true)) continue
                collect(entry, "$prefix$name/", out, depth + 1)
            } else if (entry.isFile) {
                out.add(TreeFile(prefix + name, entry))
            }
        }
    }

    private fun safeRelative(path: String): Boolean =
        path.isNotEmpty() && !path.startsWith("/") && !path.contains('\\') &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }

    /**
     * The folder picker hands over a tree of documents: no paths, no permission to ask for. Every
     * file in it is copied into the game folder, subfolders included. Only a default.xex that is the
     * one this app was recompiled from is accepted; a different one is left behind.
     */
    private fun importTree(uri: Uri) {
        val root = DocumentFile.fromTreeUri(this, uri) ?: return
        copying = true
        setBusy(true)
        progress.isIndeterminate = true
        progressText.text = getString(R.string.wd_reading_folder)
        thread(name = "read-folder") {
            val files = ArrayList<TreeFile>()
            var total = 0L
            try {
                collect(root, "", files, 0)
                total = files.sumOf { it.doc.length() }
            } catch (_: Throwable) {
            }
            handler.post {
                copying = false
                progress.isIndeterminate = false
                setBusy(false)
                progressText.text = ""
                if (files.isEmpty()) {
                    message(getString(R.string.wd_folder_empty))
                    return@post
                }
                val target = gameDirectory().apply { mkdirs() }
                val free = StatFs(target.absolutePath).availableBytes
                AlertDialog.Builder(this)
                    .setTitle(R.string.wd_btn_folder)
                    .setMessage(
                        getString(
                            R.string.wd_folder_import_explained,
                            android.text.format.Formatter.formatFileSize(this, total),
                            android.text.format.Formatter.formatFileSize(this, free),
                        )
                    )
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.wd_import) { _, _ ->
                        if (free < total) {
                            message(getString(R.string.no_space, android.text.format.Formatter.formatFileSize(this, free)))
                        } else {
                            copyTree(files, target, total)
                        }
                    }
                    .show()
            }
        }
    }

    private fun sha256Hex(doc: DocumentFile): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        contentResolver.openInputStream(doc.uri)!!.use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun copyTree(files: List<TreeFile>, target: File, total: Long) {
        copying = true
        setBusy(true)
        thread(name = "import-folder") {
            var failure: String? = null
            var done = 0L
            try {
                for (file in files) {
                    if (!copying) break
                    val relative = file.path
                    val size = file.doc.length()
                    if (!safeRelative(relative)) { done += size; continue }
                    // A default.xex other than the one this app was built from is not installed.
                    if (relative.equals("default.xex", ignoreCase = true) &&
                        !sha256Hex(file.doc).equals(BuildConfig.PES_XEX_SHA256, ignoreCase = true)
                    ) { done += size; continue }

                    val out = File(target, relative)
                    out.parentFile?.mkdirs()
                    // Skip only byte-identical files. A same-size file with different
                    // contents must be replaced by the selected source folder.
                    if (out.isFile && out.length() == size &&
                        sha256Hex(out).equals(sha256Hex(file.doc), ignoreCase = true)
                    ) { done += size; continue }
                    val part = File(out.parentFile, out.name + ".part")
                    contentResolver.openInputStream(file.doc.uri)!!.use { input ->
                        activeCopyStream = input
                        part.outputStream().use { output ->
                            val buffer = ByteArray(4 shl 20)
                            var shown = 0L
                            while (copying) {
                                val n = input.read(buffer)
                                if (n <= 0) break
                                output.write(buffer, 0, n)
                                done += n
                                if (done - shown > 16L * 1024 * 1024) {
                                    shown = done
                                    val percent = if (total > 0) ((done * 100) / total).toInt() else 0
                                    val d = done
                                    handler.post {
                                        progress.progress = if (total > 0) ((d * 1000) / total).toInt() else 0
                                        progressText.text = getString(R.string.copying_file, relative, percent)
                                    }
                                }
                            }
                        }
                    }
                    if (!copying || part.length() != size) { part.delete(); break }
                    if (!part.renameTo(out)) { part.delete(); failure = "could not write $relative"; break }
                }
                if (failure == null && !copying) failure = getString(R.string.install_cancelled)
            } catch (error: Throwable) {
                failure = if (!copying) getString(R.string.install_cancelled) else (error.message ?: "copy failed")
            } finally {
                activeCopyStream = null
            }
            handler.post {
                copying = false
                setBusy(false)
                if (failure == null) {
                    completed(target)
                } else {
                    progressText.text = failure
                    message(failure!!)
                }
            }
        }
    }

    // ---- installing from the discs -----------------------------------------------------

    private fun start() {
        if (!NativeBridge.isLoaded() || running) return
        if (discs[0] == null || discs[1] == null) {
            message(getString(R.string.wd_need_both_discs))
            return
        }
        val jobs = listOf(1 to discs[0]!!, 2 to discs[1]!!)
        val target = gameDirectory()
        target.mkdirs()

        val free = StatFs(target.absolutePath).availableBytes
        if (free < 8L * 1024 * 1024 * 1024 * jobs.size) {
            AlertDialog.Builder(this)
                .setTitle(R.string.wd_install_title)
                .setMessage(getString(R.string.wd_no_space, android.text.format.Formatter.formatFileSize(this, free)))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.wd_continue) { _, _ -> reallyStart(jobs, target) }
                .show()
            return
        }
        reallyStart(jobs, target)
    }

    private fun reallyStart(jobs: List<Pair<Int, String>>, target: File) {
        running = true
        setBusy(true)
        handler.post(tick)

        // The runtime's installer blocks: it is copying gigabytes. It runs on a thread of its own, the
        // discs one after the other into the same folder, and the screen polls it.
        thread(name = "install") {
            var error: String? = null
            for ((number, path) in jobs) {
                label = getString(R.string.wd_progress_disc, number) + " "
                val result = try {
                    NativeBridge.nativeInstall(path, target.absolutePath)
                } catch (failure: Throwable) {
                    failure.message ?: "unexpected failure"
                }
                if (result != null) {
                    error = if (result == "cancelled" || jobs.size == 1) result else "Disc $number: $result"
                    break
                }
            }
            handler.post { finished(error, target) }
        }
    }

    private fun finished(error: String?, target: File) {
        running = false
        label = ""
        handler.removeCallbacks(tick)
        setBusy(false)

        if (error == null) {
            completed(target)
            return
        }
        val text = if (error == "cancelled") getString(R.string.install_cancelled)
        else getString(R.string.install_failed, error)
        progressText.text = text
        message(text)
    }

    private fun safelyInstalled(target: File): Boolean = try {
        NativeBridge.isLoaded() && NativeBridge.nativeGameInstalled(target.absolutePath)
    } catch (_: Throwable) {
        false
    }

    /** Everything chosen is copied. The game can start only once the matching default.xex is among it. */
    private fun completed(target: File) {
        if (!safelyInstalled(target)) {
            progressText.text = getString(R.string.wd_need_xex)
            message(getString(R.string.wd_need_xex))
            return
        }
        installedDone(target)
    }

    private fun installedDone(target: File) {
        prefs.gameDirectory = target.absolutePath
        progressText.text = getString(R.string.install_done)
        if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) {
            GameActivity.start(this)
            finish()
        } else {
            AlertDialog.Builder(this)
                .setTitle(R.string.wd_install_title)
                .setMessage(R.string.install_done)
                .setPositiveButton(R.string.play) { _, _ ->
                    GameActivity.start(this)
                    finish()
                }
                .setNegativeButton(R.string.close) { _, _ -> finish() }
                .show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        copying = false
        try { activeCopyStream?.close() } catch (_: Throwable) {}
        // An install that outlives its screen would write into a folder nobody is watching; it is
        // stopped, and what was copied is kept for next time.
        if (running && NativeBridge.isLoaded()) NativeBridge.nativeCancelInstall()
    }
}
