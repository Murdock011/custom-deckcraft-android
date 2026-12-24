package ai.storyteller.deckcraft.nativeapp

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.hardware.display.DisplayManager
import android.content.res.Configuration
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContract
import java.io.File
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import android.graphics.Color
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.androidgamesdk.GameActivity

/**
 * GameActivity with the system-bar and keyboard insets applied as padding on the content view, so
 * the native surface is laid out above the status bar, the navigation bar and the soft keyboard.
 *
 * Text input goes through [ImeView], a 1x1 focusable view with its own InputConnection, so the
 * keyboard composes and commits text the way it does in a text field. GameActivity's own
 * GameTextInput is not used for typing.
 */
class MainActivity : GameActivity() {
    private val handler = Handler(Looper.getMainLooper())
    /** Whether the keyboard is on screen, from the window insets. */
    private var imeShownNow = false
    /** Set across a rotation when the keyboard was hidden before it: the insets listener hides it again. */
    private var keepImeHidden = false
    private var keyboardShown = false
    /** Set on resume: the keyboard is not shown again until the document is edited or the screen is tapped. */
    private var resumeHold = false
    private lateinit var imeView: ImeView

    // The text the input method reads: the paragraph around the caret, with Rust's composition in it.
    // Rust's copy is pulled each poll, and this side's own edits (below) keep it right in between.
    private var ctxText = ""
    private var ctxCaret = 0
    private var ctxComp = -1
    private var ctxCompEnd = -1

    /** Messages sent to Rust. A context from Rust is taken only once Rust has read them all. */
    private var sent = 0L

    private fun send(kind: Int, text: String, a: Int, b: Int) {
        sent++
        nativeIme(kind, text, a, b)
    }

    /** Takes Rust's context when it has read every message sent (its count matches [sent]). */
    private fun pullContext() {
        val raw = nativeContext()
        val f = raw.split('\u0001', limit = 5)
        if (f.size < 5 || f[0].toLongOrNull() != sent) return
        ctxCaret = f[1].toIntOrNull() ?: return
        val comp = f[2].toIntOrNull() ?: -1
        // Rust dropped the composition (the caret moved away from it, or the words were not where the
        // keyboard thought): the keyboard still has its composing span, so restart the input to make it
        // drop that span too. Posted, so this never runs inside onCreateInputConnection.
        if (ctxComp >= 0 && comp < 0) {
            imeView.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.restartInput(imeView)
            }
        }
        ctxComp = comp
        ctxCompEnd = f[3].toIntOrNull() ?: -1
        ctxText = f[4]
    }

    /**
     * egui asked for a reset of the input method (a tap or key press during a composition) and waits for
     * the platform to say it is done. Android says nothing, so this restarts the input and answers.
     * Messages sent before the answer are stale and Rust refuses them; those after it are new. That
     * order is the acknowledgement egui needs.
     */
    private fun answerReset() {
        val id = nativeResetRequest()
        if (id.isEmpty()) return
        ctxComp = -1
        ctxCompEnd = -1
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.restartInput(imeView)
        send(6, id, 0, 0)
    }

    /**
     * Enter or Tab moved the edit to the next line: the keyboard starts over there at once, rather than on the next
     * poll (which lands after the next word's first letter and drops the one after it).
     */
    private fun movedOn() {
        ctxText = ""
        ctxCaret = 0
        ctxComp = -1
        ctxCompEnd = -1
        imeView.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.restartInput(imeView)
        }
    }

    /** Replaces the context's UTF-16 range [s, e) with [t]; the composition is [t] when [composing]. */
    private fun edit(s: Int, e: Int, t: String, composing: Boolean) {
        val lo = minOf(s, e).coerceIn(0, ctxText.length)
        val hi = maxOf(s, e).coerceIn(0, ctxText.length)
        ctxText = ctxText.substring(0, lo) + t + ctxText.substring(hi)
        ctxCaret = lo + t.length
        ctxComp = if (composing && t.isNotEmpty()) lo else -1
        ctxCompEnd = if (ctxComp >= 0) lo + t.length else -1
    }

    /** The range a new text replaces: the composition if there is one, else nothing at the caret. */
    private fun replacedRange(): Pair<Int, Int> = if (ctxComp >= 0 && ctxCompEnd >= ctxComp) Pair(ctxComp, ctxCompEnd) else Pair(ctxCaret, ctxCaret)

    /** The index [i] steps back over one code point (a surrogate pair counts once). */
    private fun stepBack(i: Int): Int = if (i >= 2 && Character.isLowSurrogate(ctxText[i - 1]) && Character.isHighSurrogate(ctxText[i - 2])) i - 2 else i - 1

    /** The index one code point after [i]. */
    private fun stepForward(i: Int): Int = if (i + 1 < ctxText.length && Character.isHighSurrogate(ctxText[i]) && Character.isLowSurrogate(ctxText[i + 1])) i + 2 else i + 1

    /**
     * Erases [before] and [after] around the caret in the context, in code points or UTF-16 units.
     * Returns the code points erased before and after, which is what Rust counts.
     */
    private fun eraseAround(before: Int, after: Int, codePoints: Boolean): Pair<Int, Int> {
        val caret = ctxCaret.coerceIn(0, ctxText.length)
        var lo = caret
        var hi = caret
        if (codePoints) {
            var k = before.coerceAtLeast(0)
            while (k-- > 0 && lo > 0) lo = stepBack(lo)
            k = after.coerceAtLeast(0)
            while (k-- > 0 && hi < ctxText.length) hi = stepForward(hi)
        } else {
            lo = (lo - before.coerceAtLeast(0)).coerceAtLeast(0)
            hi = (hi + after.coerceAtLeast(0)).coerceAtMost(ctxText.length)
        }
        val beforeCp = Character.codePointCount(ctxText, lo, caret)
        val afterCp = Character.codePointCount(ctxText, caret, hi)
        ctxText = ctxText.substring(0, lo) + ctxText.substring(hi)
        ctxCaret = lo
        ctxComp = -1
        ctxCompEnd = -1
        return Pair(beforeCp, afterCp)
    }

    private var gpuDialogShown = false
    /** Whether the screen was turned to landscape for a slide show (see the poll). */
    private var wasPresenting = false

    private val keyboardPoll = object : Runnable {
        override fun run() {
            if (!gpuDialogShown && nativeGpuFailed()) {
                // The native side could not set up the GPU (see gpu_setup in android.rs). Say so instead of a blank screen.
                gpuDialogShown = true
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("This phone's graphics driver isn't supported (GPU init failed). Please report this.")
                    .setCancelable(false)
                    .setPositiveButton("Close") { _, _ ->
                        finishAndRemoveTask()
                        handler.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 300)
                    }
                    .show()
            }
            nativeTakeRequest().takeIf { it.isNotEmpty() }?.let { files.add(it); nextFile() }
            nativeTakeClip().takeIf { it.isNotEmpty() }?.let { clipboard.setPrimaryClip(ClipData.newPlainText("DeckCraft", it.substring(1))) }
            if (nativeQuitRequested()) {
                // Close: the save prompt already ran. End the process too, so the next launch is a cold start.
                nativeFlushRecovery()
                finishAndRemoveTask()
                handler.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 300)
                return
            }
            // How many screens are connected: Presenter View needs a second one (a phone has one).
            nativeSetDisplays((getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).displays.size)
            // A slide show is wider than tall: turn the screen sideways for it, and hand the choice back after.
            val presenting = nativeIsPresenting()
            if (presenting != wasPresenting) {
                wasPresenting = presenting
                requestedOrientation = if (presenting) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            // After a resume the keyboard stays down unless the document was being edited or the user taps.
            val want = nativeWantsKeyboard() && (!resumeHold || nativeCanvasEditing())
            if (want) {
                answerReset()
                pullContext()
            }
            if (want != keyboardShown) {
                keyboardShown = want
                if (want) showKeyboard() else hideKeyboard()
            } else if (want && !imeView.isFocused) {
                // A tap on the game surface takes focus from ImeView. Take it back only: restarting the input
                // or asking for the keyboard again on every tap is what made it hide and reappear.
                imeView.requestFocus()
            }
            handler.postDelayed(this, 150)
        }
    }

    // File requests from Rust (files.rs): "save\tticket\tname\tpath", "write\tticket\turi\tpath" or
    // "open\tdocument", one at a time.
    private val files = ArrayDeque<String>()
    private var filesBusy = false
    private var saveTicket = 0L
    private var saveSource = ""

    /** File copies run here, off the main thread: a large file or a slow provider (cloud storage) must not freeze the screen. */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Writes [src] over the document at [uri] and checks that every byte arrived. */
    private fun copyOut(uri: Uri, src: File) {
        val out = contentResolver.openOutputStream(uri, "wt") ?: throw java.io.FileNotFoundException(uri.toString())
        val copied = out.use { o -> src.inputStream().use { it.copyTo(o) }.also { o.flush() } }
        if (copied != src.length()) throw java.io.IOException("only $copied of ${src.length()} bytes were written")
    }

    /** Copies the document at [uri] to a new cache file and returns it. */
    private fun copyIn(uri: Uri): File {
        val dest = File(cacheDir, "open-${System.nanoTime()}.bin")
        try {
            contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } }
                ?: throw java.io.FileNotFoundException(uri.toString())
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
        return dest
    }

    /** Ends the file step that [filesBusy] holds, from any thread, and starts the next one. */
    private fun fileStepDone() {
        handler.post {
            filesBusy = false
            nextFile()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // A save picker can outlive the process: its result still needs the cache file it saves.
        outState.putLong("saveTicket", saveTicket)
        outState.putString("saveSource", saveSource)
    }

    private companion object {
        const val PPTX_MIME = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

        /**
         * Whether an activity in this process has started the native UI loop. The loop (eframe) can run only
         * once per process, so a second activity (the system recreates MainActivity for a change it cannot be
         * told to handle itself, such as a resource overlay or a theme colour change) hands over to
         * [RestartActivity], which ends this process and starts a fresh one.
         */
        @Volatile
        var nativeStarted = false
    }

    /** This instance is the second one in the process: it only hands over to [RestartActivity] and finishes. */
    private var restarting = false

    private class CreateDoc : ActivityResultContract<Pair<String, String>, Uri?>() {
        override fun createIntent(context: Context, input: Pair<String, String>) =
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(input.second).putExtra(Intent.EXTRA_TITLE, input.first)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? = if (resultCode == RESULT_OK) intent?.data else null
    }

    private class OpenDoc : ActivityResultContract<Array<String>, Uri?>() {
        override fun createIntent(context: Context, input: Array<String>) =
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, input)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? = if (resultCode == RESULT_OK) intent?.data else null
    }

    private val createDoc = registerForActivityResult(CreateDoc()) { uri ->
        val ticket = saveTicket
        val src = File(saveSource)
        if (uri == null) {
            nativeSaveDone(ticket, 0, "", "")
            src.delete()
            fileStepDone()
        } else {
            io.execute {
                try {
                    copyOut(uri, src)
                    keepAccess(uri)
                    nativeSaveDone(ticket, 1, uri.toString(), displayName(uri))
                } catch (e: Exception) {
                    nativeSaveDone(ticket, -1, e.message ?: e.toString(), "")
                }
                src.delete()
                fileStepDone()
            }
        }
    }

    private val openDoc = registerForActivityResult(OpenDoc()) { uri ->
        if (uri == null) {
            nativeOpenCancelled()
            fileStepDone()
        } else {
            io.execute {
                val name = displayName(uri)
                try {
                    val dest = copyIn(uri)
                    keepAccess(uri)
                    nativeOpened(name, dest.path, uri.toString())
                } catch (e: Exception) {
                    nativeNotice(readFailure(name, e))
                    nativeOpenCancelled()
                }
                fileStepDone()
            }
        }
    }

    /** Keep read and write access to a picked document after a restart, if the provider allows it. */
    private fun keepAccess(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: SecurityException) {
            // Read only, or not persistable: keep the read access if the provider allows it. Otherwise
            // the picker's access lasts while the app runs.
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e2: SecurityException) {
                // Not persistable at all.
            }
        }
    }

    /** The provider's display name for [uri], or its last path segment when the provider has none. */
    private fun displayName(uri: Uri): String {
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
        return name ?: uri.lastPathSegment ?: "document"
    }

    private fun nextFile() {
        if (filesBusy) return
        val line = files.removeFirstOrNull() ?: return
        val f = line.split('\t')
        if (f[0] == "write") {
            // Plain Save of a picked presentation: rewrite it without a picker, off the main thread.
            val src = File(f[3])
            val ticket = f[1].toLong()
            val uri = Uri.parse(f[2])
            filesBusy = true
            io.execute {
                var failure: Exception? = null
                try {
                    copyOut(uri, src)
                    nativeSaveDone(ticket, 1, f[2], displayName(uri))
                    src.delete()
                } catch (e: Exception) {
                    failure = e
                }
                val err = failure
                handler.post {
                    if (err == null) {
                        filesBusy = false
                        nextFile()
                    } else {
                        // The document did not take the bytes (a read-only grant from a VIEW, a full disk, a
                        // provider that went away): keep the cache copy and ask where to save, as Save As does.
                        nativeNotice("Couldn't save ${displayName(uri)}: ${err.message ?: err}. Choose where to save.")
                        saveTicket = ticket
                        saveSource = f[3]
                        createDoc.launch(Pair(displayName(uri), PPTX_MIME))
                    }
                }
            }
            return
        }
        filesBusy = true
        if (f[0] == "save") {
            // The system's Create dialog names the new document; the cache file holds its bytes.
            saveTicket = f[1].toLong()
            saveSource = f[3]
            val name = f[2]
            val mime = if (name.endsWith(".pptx", ignoreCase = true)) PPTX_MIME else android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            createDoc.launch(Pair(name, mime))
        } else {
            // What the picker is for: a presentation, or a picture, sound or video to put on a slide.
            openDoc.launch(when (f.getOrNull(1)) {
                "picture" -> arrayOf("image/*")
                "audio" -> arrayOf("audio/*")
                "video" -> arrayOf("video/*")
                else -> arrayOf(
                    PPTX_MIME,
                    "application/vnd.openxmlformats-officedocument.presentationml.slideshow",
                    "application/vnd.openxmlformats-officedocument.presentationml.template",
                    "application/octet-stream",
                )
            })
        }
    }

    /** Why a document could not be opened, in words the status line can show. */
    private fun readFailure(name: String, e: Exception): String = when (e) {
        is java.io.FileNotFoundException -> "$name is no longer there. It was moved, renamed or deleted."
        is SecurityException -> "DeckCraft can no longer open $name. Open it again from File > Open."
        else -> "Couldn't open $name: ${e.message ?: e.toString()}"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (nativeStarted) {
            // Recreated in a process whose UI loop already ran: restart the app, recovering the work (the
            // old instance flushed it in onDestroy). The helper runs in its own process, so it outlives this one.
            restarting = true
            startActivity(Intent(this, RestartActivity::class.java).putExtra("pid", android.os.Process.myPid()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        nativeStarted = true
        savedInstanceState?.let {
            saveTicket = it.getLong("saveTicket")
            saveSource = it.getString("saveSource") ?: ""
        }
        val content = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            // The native side gets touch positions in window pixels, not relative to the padded surface.
            nativeSetInsets(bars.left, bars.top)
            imeShownNow = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (keepImeHidden && imeShownNow) {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
            }
            WindowInsetsCompat.CONSUMED
        }
        imeView = ImeView()
        (content as FrameLayout).addView(imeView, FrameLayout.LayoutParams(1, 1))
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Back closes the innermost open dialog, sheet page, sheet, menu or Backstage first.
                if (nativeCanGoBack()) send(4, "", KeyEvent.KEYCODE_ESCAPE, 0) else leave()
            }
        })
        clipboard.addPrimaryClipChangedListener(clipListener)
        reportNight(resources.configuration)
        handler.post(keyboardPoll)
        // A restored instance (process death) must not reopen the document it was launched with.
        // A launch from Recents hands over the intent that first started the task: that document was opened already.
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) handleIntent(intent)
    }

    // singleTask: a document opened from another app while DeckCraft runs arrives here.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** Open with (VIEW, EDIT) and Share (SEND) from the manifest's filters: a document another app sent. */
    private fun handleIntent(intent: Intent) {
        val uri = when (intent.action) {
            Intent.ACTION_VIEW, Intent.ACTION_EDIT -> intent.data
            Intent.ACTION_SEND -> streamExtra(intent)
            else -> null
        } ?: return
        openIncoming(uri, intent.type?.substringBefore(';')?.trim() ?: "")
    }

    @Suppress("DEPRECATION") // minSdk 29: getParcelableExtra(String) is the form that works on every supported API.
    private fun streamExtra(intent: Intent): Uri? = intent.getParcelableExtra(Intent.EXTRA_STREAM)

    /**
     * Reads a document another app handed over and opens it like a picked one, so the unsaved-changes
     * prompt and Save all apply. VIEW grants are often temporary: keeping access is tried, not required.
     */
    private fun openIncoming(uri: Uri, mime: String) {
        val name = displayName(uri)
        if (!nativeAccepts(name, mime)) {
            nativeNotice("Couldn't open $name: DeckCraft opens PowerPoint-format and DeckCraft presentations.")
            return
        }
        if (uri.scheme == "content") keepAccess(uri)
        io.execute {
            try {
                nativeOpened(name, copyIn(uri).path, uri.toString())
            } catch (e: Exception) {
                nativeNotice(readFailure(name, e))
            }
        }
    }

    // GameActivity passes key events to the native side before the back dispatcher sees them.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (nativeCanGoBack()) send(4, "", KeyEvent.KEYCODE_ESCAPE, 0) else leave()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * Back with nothing open: go to the background instead of finishing. The process (and the
     * open document) stays; eframe can run only once per process, so a finished activity would
     * leave the next launch without a running UI loop.
     */
    private fun leave() {
        moveTaskToBack(true)
    }

    private val clipboard by lazy { getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { readClip() }

    /** Hand the system clip's text to Rust, which Paste reads. Android only lets the focused app read it. */
    private fun readClip() {
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
        nativeClip(text)
    }

    // configChanges includes uiMode, so a dark mode switch arrives here instead of recreating the activity.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        reportNight(newConfig)
        // Rotation makes Android show the keyboard again for the focused canvas, even after Back hid it.
        // If the keyboard was hidden before the rotation, keep it hidden for a short while (insets listener).
        if (!imeShownNow) {
            keepImeHidden = true
            handler.postDelayed({ keepImeHidden = false }, 1500)
        }
    }

    private fun reportNight(c: Configuration) {
        val night = c.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        // The system-bar padding shows the window background, which the Light theme keeps light:
        // match it to the header colour and flip the bar icons so they stay readable.
        window.decorView.setBackgroundColor(if (night) Color.rgb(18, 19, 23) else Color.rgb(250, 250, 250))
        WindowCompat.getInsetsController(window, window.decorView).run {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        nativeSetNight(night)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (restarting || !hasFocus) return
        readClip()
        // Returning from Recents: Android restores the soft keyboard for the focused imeView before the poll runs.
        // Hide it here when the poll would not want it, and drop the focus that restores it.
        if (!(nativeWantsKeyboard() && (!resumeHold || nativeCanvasEditing()))) {
            keyboardShown = false
            imeView.clearFocus()
            hideKeyboard()
        }
    }

    override fun onResume() {
        super.onResume()
        if (restarting) return
        resumeHold = true
    }

    // A tap is the user asking for the keyboard again (a settings field, the canvas): end the resume hold.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) resumeHold = false
        return super.dispatchTouchEvent(ev)
    }

    // Android may kill a backgrounded process without warning: copy unsaved work now. nativeFlushRecovery
    // writes the latest copies on this thread (Rust, recovery), so it does not need the window to draw.
    override fun onPause() {
        super.onPause()
        if (!restarting) nativeFlushRecovery()
    }

    override fun onStop() {
        super.onStop()
        if (!restarting) nativeFlushRecovery()
    }

    override fun onDestroy() {
        if (restarting) {
            // Nothing was set up in this instance; RestartActivity ends the process.
            super.onDestroy()
            return
        }
        // Copy unsaved work first (Rust writes the copies on this thread).
        nativeFlushRecovery()
        // The UI loop ends with the activity and cannot start twice in one process. When the activity is
        // finishing (Back from Home, Close, removed from Recents), end the process so the next launch is a
        // cold start. When the system is only recreating it, keep the process: the new instance's onCreate
        // hands over to RestartActivity, which restarts the app from a live, visible activity (a restart
        // scheduled from a dying process would be blocked by Android's background-start limits). The kill
        // runs on its own thread: super.onDestroy() can wait on the native loop.
        if (isFinishing) Thread { android.os.Process.killProcess(android.os.Process.myPid()) }.start()
        clipboard.removePrimaryClipChangedListener(clipListener)
        handler.removeCallbacks(keyboardPoll)
        io.shutdown()
        super.onDestroy()
    }

    private fun showKeyboard() {
        // The keyboard comes up on the current text: the copy from before it went down may be stale.
        pullContext()
        imeView.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.restartInput(imeView)
        imm.showSoftInput(imeView, 0)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(imeView.windowToken, 0)
    }

    /** Rust side (android.rs): kind 0 commit, 1 composing text, 2 finish, 3 delete surrounding, 4 key. */
    private external fun nativeIme(kind: Int, text: String, a: Int, b: Int)

    /** Left and top padding in pixels that touch positions must be shifted by. */
    private external fun nativeSetInsets(left: Int, top: Int)

    /** Next file request from Rust, or an empty string. */
    private external fun nativeTakeRequest(): String

    /** A save ended: status 1 saved ([msg] is the document URI, [display] its name), 0 cancelled, else failed with [msg]. */
    private external fun nativeSaveDone(ticket: Long, status: Int, msg: String, display: String)

    /** A file operation failed: say [msg] on the status line. */
    private external fun nativeNotice(msg: String)

    /** The user picked the document at [uri]; its bytes are in the cache file at [path]. */
    private external fun nativeOpened(name: String, path: String, uri: String)

    /** The picker was dismissed, or the picked file could not be read: the open request is over. */
    private external fun nativeOpenCancelled()

    /** Next copy for the system clipboard, prefixed with "c", or an empty string. */
    private external fun nativeTakeClip(): String

    /** Whether the system is in night mode. */
    private external fun nativeSetNight(night: Boolean)

    /** The system clipboard's text. */
    private external fun nativeClip(text: String)

    /** The activity is being backgrounded: write a recovery copy of unsaved work. */
    private external fun nativeFlushRecovery()

    /** Whether egui wants the soft keyboard. */
    private external fun nativeWantsKeyboard(): Boolean

    /** Whether the document canvas is being edited (no dialog, sheet or Backstage open). */
    private external fun nativeCanvasEditing(): Boolean

    /** Whether File › Close asked to end the app. */
    private external fun nativeQuitRequested(): Boolean

    /** The text around the caret for the input method: ack, caret, composing start and end, text. */
    private external fun nativeContext(): String
    private external fun nativeResetRequest(): String
    private external fun nativeIsPresenting(): Boolean
    private external fun nativeSetDisplays(count: Int)

    /** Whether Android Back has a sheet, menu or Backstage to close. */
    private external fun nativeCanGoBack(): Boolean

    /** Whether the native side could not set up the GPU (shows the driver dialog). */
    private external fun nativeGpuFailed(): Boolean

    /** Whether DeckCraft opens a document with this name and MIME type (files.rs accepts_document). */
    private external fun nativeAccepts(name: String, mime: String): Boolean

    private inner class ImeView : View(this@MainActivity) {
        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onCheckIsTextEditor(): Boolean = true

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
            // The keyboard reads the text and caret when it attaches: give it Rust's current context.
            pullContext()
            outAttrs.initialSelStart = ctxCaret
            outAttrs.initialSelEnd = ctxCaret
            return Connection(this)
        }
    }

    /**
     * The keyboard's view of the text. Each edit changes the context at once (so the next read sees
     * it) and goes to Rust, which applies it to the document; Rust's context then replaces this one.
     */
    private inner class Connection(view: View) : BaseInputConnection(view, true) {
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val t = text?.toString() ?: ""
            replacedRange().let { edit(it.first, it.second, t, composing = false) }
            send(0, t, 0, 0)
            if (t.contains('\n') || t.contains('\r')) movedOn()
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val t = text?.toString() ?: ""
            replacedRange().let { edit(it.first, it.second, t, composing = true) }
            send(1, t, 0, 0)
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            // Words already in the text the keyboard wants to replace (a suggestion tapped over a word).
            // Rust marks them as the composition if they are where the keyboard says; if not, its next
            // context has no composition and pullContext restarts the input.
            val lo = minOf(start, end).coerceIn(0, ctxText.length)
            val hi = maxOf(start, end).coerceIn(0, ctxText.length)
            if (lo < hi) {
                ctxComp = lo
                ctxCompEnd = hi
                send(5, "", lo, hi)
            }
            return true
        }

        override fun finishComposingText(): Boolean {
            ctxComp = -1
            ctxCompEnd = -1
            send(2, "", 0, 0)
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val (b, a) = eraseAround(beforeLength, afterLength, codePoints = false)
            send(3, "", b, a)
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            val (b, a) = eraseAround(beforeLength, afterLength, codePoints = true)
            send(3, "", b, a)
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.keyCode == KeyEvent.KEYCODE_DEL) eraseAround(1, 0, codePoints = true)
                // A printable key the keyboard sends as a key event (the first key after Enter did this)
                // carries its character as a commit; a bare key code would be dropped by Rust.
                val c = event.unicodeChar
                if (c >= 32 && event.keyCode != KeyEvent.KEYCODE_FORWARD_DEL) {
                    val t = String(Character.toChars(c))
                    replacedRange().let { edit(it.first, it.second, t, composing = false) }
                    send(0, t, 0, 0)
                } else {
                    send(4, "", event.keyCode, 0)
                    if (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_TAB) movedOn()
                }
            }
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            send(4, "", KeyEvent.KEYCODE_ENTER, 0)
            movedOn()
            return true
        }

        // The context's text before and after the caret, `n` UTF-16 units (a surrogate pair is kept whole).
        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            if (n <= 0) return ""
            val end = ctxCaret.coerceIn(0, ctxText.length)
            var start = (end - n).coerceAtLeast(0)
            if (start in 1 until end && Character.isLowSurrogate(ctxText[start])) start++
            return ctxText.substring(start, end)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence {
            if (n <= 0) return ""
            val start = ctxCaret.coerceIn(0, ctxText.length)
            var end = (start + n).coerceAtMost(ctxText.length)
            if (end in start + 1 until ctxText.length && Character.isHighSurrogate(ctxText[end - 1])) end--
            return ctxText.substring(start, end)
        }

        // Selections are not reported: the caret is the only position the context knows.
        override fun getSelectedText(flags: Int): CharSequence = ""

        override fun getCursorCapsMode(reqModes: Int): Int = TextUtils.getCapsMode(ctxText, ctxCaret.coerceIn(0, ctxText.length), reqModes)

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? = ExtractedText().apply {
            text = ctxText
            startOffset = 0
            selectionStart = ctxCaret
            selectionEnd = ctxCaret
        }

        // Rust moves the caret only by keys and touches; an input method's request is not applied.
        override fun setSelection(start: Int, end: Int): Boolean = true
    }
}
