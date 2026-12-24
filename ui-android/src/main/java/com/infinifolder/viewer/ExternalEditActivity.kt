package com.infinifolder.viewer

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.infinifolder.theme.ThemeChangeListener
import com.infinifolder.theme.ThemeColors
import com.infinifolder.theme.ThemeManager
import android.widget.*
import com.infinifolder.storage.*
import java.io.IOException

/** External program handoff, explicit completion and conflict decisions; independent of the browser. */
class ExternalEditActivity : ViewerActivity(), ThemeChangeListener {
    private lateinit var store: ExternalEdits
    private var session: ExternalEdits.Session? = null
    private lateinit var column: LinearLayout
    private lateinit var status: TextView
    private lateinit var title: TextView
    private lateinit var progress: ProgressBar
    private var progressPhase: String? = null
    private var progressStartedAt = 0L
    private var previousProgressBytes = 0L
    private var busy = false
    private val feedbackHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val revealPreparation = Runnable {
        if (busy && !awaitingEditor && !isFinishing && !isDestroyed) showAfterReview()
    }
    private var pendingCopyName: String? = null
    private var pendingReview = false
    private var pendingLaunch = false
    private var awaitingEditor = false
    private var editorPaused = false
    private var reviewingWindow = false
    private var reviewWindowAlpha = 1f
    private var reviewWindowFlags = 0
    private val reviewFlagMask = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_DIM_BEHIND
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.init(applicationContext)
        setTheme(com.infinifolder.viewer.common.R.style.ExternalEditHandoffTheme)
        super.onCreate(savedInstanceState)
        hideForReview()
        store = ExternalEdits(this)
        column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(12)) }
        title = TextView(this).apply { textSize = 18f; setTypeface(typeface, android.graphics.Typeface.BOLD); text = intent.getStringExtra("displayName") ?: "External file" }
        status = TextView(this).apply { textSize = 14f; text = "Preparing file…"; setPadding(0, dp(8), 0, dp(8)) }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; visibility = View.GONE }
        column.addView(title); column.addView(status); column.addView(progress,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)))
        setContentView(object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(
                    (resources.displayMetrics.heightPixels * .8f).toInt(), View.MeasureSpec.AT_MOST))
            }
        }.apply { isFillViewport = false; addView(column) })
        setFinishOnTouchOutside(false)
        window.setLayout(minOf(dp(480), (resources.displayMetrics.widthPixels * .92f).toInt()), ViewGroup.LayoutParams.WRAP_CONTENT)
        ThemeManager.addListener(this)
        applyTheme(ThemeManager.activeTheme)
        val id = savedInstanceState?.getString("session") ?: intent.getStringExtra("session")
        pendingCopyName = savedInstanceState?.getString("copy_name")
        awaitingEditor = savedInstanceState?.getBoolean("awaiting_editor", false) ?: false
        editorPaused = awaitingEditor
        if (id != null) {
            work("Checking working copy…") {
                val restored = store.find(id)
                runOnUiThread {
                    session = restored
                    if (restored == null) finish()
                    else if (!awaitingEditor) reviewChanges()
                }
            }
        } else if (intent.data != null && (savedInstanceState != null ||
                intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)) {
            // The source in a restored task is not a new request to launch an editor.
            finish()
        } else if (intent.data != null) {
            work("Preparing file…", showProgress = true) {
                val prepared = store.prepare(intent.data!!, ::report)
                session = prepared
                runOnUiThread {
                    intent.putExtra("session", prepared.id)
                    launchEditor()
                }
            }
        } else showPending()
    }
    override fun onPause() {
        if (awaitingEditor) editorPaused = true
        super.onPause()
    }
    override fun onResume() {
        super.onResume()
        // VIEW receivers have no completion callback. Returning to this window
        // is an opportunity to check bytes, not permission to revoke their URI.
        if (awaitingEditor && editorPaused) {
            awaitingEditor = false
            editorPaused = false
            reviewChanges()
        }
    }
    override fun onThemeChanged(theme: ThemeColors) { runOnUiThread { if (!isDestroyed) applyTheme(theme) } }
    private fun applyTheme(theme: ThemeColors) {
        window.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
            setColor(theme.alternateBackground); cornerRadius = dp(theme.cornerRadiusDp.toInt()).toFloat()
        })
        column.background = null
        fun style(view: View) {
            if (view is TextView) view.setTextColor(if (view is Button) theme.buttonText else if (view === status) theme.textSecondary else theme.textPrimary)
            if (view is Button) view.backgroundTintList = android.content.res.ColorStateList.valueOf(theme.buttonBackground)
            if (view is ViewGroup) for (i in 0 until view.childCount) style(view.getChildAt(i))
        }
        style(column)
        val tint = android.content.res.ColorStateList.valueOf(theme.accent)
        progress.progressTintList = tint; progress.indeterminateTintList = tint
    }
    private fun clearActions() { while (column.childCount > 3) column.removeViewAt(3) }
    private fun hideForReview() {
        if (reviewingWindow) return
        val attributes = window.attributes
        reviewWindowAlpha = attributes.alpha
        reviewWindowFlags = attributes.flags and reviewFlagMask
        attributes.alpha = 0f
        attributes.flags = (attributes.flags and reviewFlagMask.inv()) or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        window.attributes = attributes
        reviewingWindow = true
    }
    private fun showAfterReview() {
        if (!reviewingWindow) return
        val attributes = window.attributes
        attributes.alpha = reviewWindowAlpha
        attributes.flags = (attributes.flags and reviewFlagMask.inv()) or reviewWindowFlags
        window.attributes = attributes
        reviewingWindow = false
    }
    private fun report(message: String, bytes: Long, total: Long?) {
        runOnUiThread {
            if (!isDestroyed) {
                val now = android.os.SystemClock.uptimeMillis()
                if (message != progressPhase || bytes < previousProgressBytes) {
                    progressPhase = message
                    progressStartedAt = now
                }
                previousProgressBytes = bytes
                val elapsed = (now - progressStartedAt).coerceAtLeast(1L)
                val rate = bytes.toDouble() * 1000.0 / elapsed
                val rateText = if (bytes > 0 && elapsed >= 250L && rate >= 1.0) {
                    "\n" + android.text.format.Formatter.formatShortFileSize(this, rate.toLong()) + "/s" +
                        (if (total != null && total > bytes) " · " +
                            com.infinifolder.ops.formatEtaDuration(((total - bytes) / rate).toLong()) + " remaining" else "")
                } else ""
                val completed = android.text.format.Formatter.formatShortFileSize(this, bytes)
                status.text = message + "\n" + completed +
                    (if (total != null) " / " + android.text.format.Formatter.formatShortFileSize(this, total) else "") + rateText
                progress.isIndeterminate = total == null || total <= 0
                if (total != null && total > 0) progress.progress = (bytes.toDouble() / total * 100).toInt().coerceIn(0, 100)
            }
        }
    }
    private fun work(message: String, showProgress: Boolean = false, action: () -> Unit) {
        if (busy) return
        busy = true
        status.text = message
        progress.visibility = android.view.View.VISIBLE
        progress.isIndeterminate = true
        clearActions()
        // Brief local opens stay unobtrusive; a slow archive/remote copy gets
        // the same floating, themed progress surface as other file work.
        if (showProgress) feedbackHandler.postDelayed(revealPreparation, 250L)
        Thread({
            try { action() }
            catch (error: Exception) { runOnUiThread { if (!isFinishing && !isDestroyed) showFailure(error) } }
            finally { runOnUiThread {
                feedbackHandler.removeCallbacks(revealPreparation)
                busy = false
                if (!isDestroyed) {
                    progress.visibility = View.GONE
                    if (!isFinishing) {
                        if (pendingLaunch) launchEditor()
                        else if (pendingReview) reviewChanges()
                    }
                }
            } }
        }, "ExternalEditSession").start()
    }
    private fun button(label: String, action: () -> Unit) {
        column.addView(Button(this).apply {
            text = label
            setTextColor(com.infinifolder.theme.ThemeManager.activeTheme.buttonText)
            backgroundTintList = android.content.res.ColorStateList.valueOf(com.infinifolder.theme.ThemeManager.activeTheme.buttonBackground)
            setOnClickListener { if (!busy) action() }
        })
    }
    private fun showActions(message: String) {
        if (isDestroyed || isFinishing) return
        showAfterReview()
        title.text = session?.name ?: "External file"
        status.text = message
        progress.visibility = android.view.View.GONE
        clearActions()
        if (session == null) {
            if (intent.data != null) button("Retry opening file") {
                work("Preparing file…", showProgress = true) {
                    val prepared = store.prepare(intent.data!!, ::report)
                    session = prepared
                    runOnUiThread { intent.putExtra("session", prepared.id); launchEditor() }
                }
            }
            button("Unfinished external edits") { showPending() }
            return
        }
        button("Save changes") { complete(false) }
        button("Save a copy…") {
            val dialog = CacheDialogs.builder(this).setTitle("Save edited copy")
                .setItems(arrayOf("New name in original folder…", "Another folder…")) { _, which ->
                    if (which == 0) newName() else copyToFolder()
                }.create()
            dialog.show(); CacheDialogs.style(dialog)
        }
        button("More…") {
            val dialog = CacheDialogs.builder(this).setTitle("Edited file")
                .setItems(arrayOf("Open external program again", "Keep edits for later", "Discard edits…")) { _, which ->
                    when (which) { 0 -> launchEditor(); 1 -> finish(); else -> confirmDiscard() }
                }.create()
            dialog.show(); CacheDialogs.style(dialog)
        }
    }
    private fun reviewChanges() {
        pendingReview = true
        if (busy) return
        val item = session ?: return
        pendingReview = false
        // Keep the browser visible while checking. Read-only opens must not
        // flash a save dialog before we know that any local bytes changed.
        hideForReview()
        title.text = item.name
        work("Checking for local edits…") {
            val changed = store.reviewChanges(item, ::report)
            runOnUiThread {
                if (changed) showActions("This working copy has changed. Save it to the original location or keep a separate copy.")
                else finish()
            }
        }
    }
    private fun showPending() {
        session = null
        pendingReview = false
        showAfterReview()
        status.text = "Unfinished external edits"
        progress.visibility = android.view.View.GONE
        title.text = "Unfinished external edits"
        clearActions()
        work("Loading unfinished edits…") {
            val pending = store.pending()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                status.text = if (pending.isEmpty()) "No unfinished external edits." else "Tap to review, or swipe to discard."
                if (pending.isNotEmpty()) {
                    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    val scroll = object : ScrollView(this) {
                        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(
                                minOf(dp(320), (resources.displayMetrics.heightPixels * .45f).toInt()), View.MeasureSpec.AT_MOST))
                        }
                    }.apply { addView(list) }
                    column.addView(scroll)
                    pending.forEach { item -> list.addView(pendingRow(item)) }
                    button("Discard all…") { confirmDiscardPending(pending) }
                }
                button("Close") { finish() }
            }
        }
    }
    private fun pendingRow(item: ExternalEdits.Session): View {
        val colors = ThemeManager.activeTheme
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(4), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(colors.background); cornerRadius = dp(8).toFloat()
            }
            contentDescription = "Review ${item.name}"
            isClickable = true
            setOnClickListener { if (!busy) { session = item; reviewChanges() } }
        }
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(this).apply {
            text = item.name; textSize = 16f; setTextColor(colors.textPrimary)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        labels.addView(TextView(this).apply {
            text = item.ref.documentId; textSize = 12f; setTextColor(colors.textSecondary)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(TextView(this).apply {
            text = "×"; textSize = 24f; gravity = android.view.Gravity.CENTER
            setTextColor(colors.textPrimary); contentDescription = "Discard ${item.name}"
            setOnClickListener { if (!busy) confirmDiscardPending(listOf(item)) }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0f; var startY = 0f; var swiping = false
        row.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startX = event.rawX; startY = event.rawY; swiping = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    if (!swiping && kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > kotlin.math.abs(event.rawY - startY)) {
                        swiping = true; view.parent.requestDisallowInterceptTouchEvent(true)
                    }
                    if (swiping) view.translationX = dx.coerceIn(-dp(100).toFloat(), dp(100).toFloat())
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val discard = swiping && kotlin.math.abs(event.rawX - startX) >= dp(64)
                    view.animate().translationX(0f).setDuration(150).start()
                    if (!busy) { if (discard) confirmDiscardPending(listOf(item)) else if (!swiping) view.performClick() }
                    true
                }
                MotionEvent.ACTION_CANCEL -> { view.animate().translationX(0f).setDuration(150).start(); true }
                else -> true
            }
        }
        return row
    }
    private fun confirmDiscardPending(items: List<ExternalEdits.Session>) {
        val label = if (items.size == 1) "Discard ${items[0].name}?" else "Discard ${items.size} unfinished edits?"
        val dialog = CacheDialogs.builder(this).setTitle(label)
            .setMessage("Close any external editors first. Unsaved working copies will be deleted; the original files will not be changed.")
            .setPositiveButton("Discard") { _, _ -> removePending(items) }
            .setNegativeButton("Keep", null).create()
        dialog.show(); CacheDialogs.style(dialog)
    }
    private fun removePending(items: List<ExternalEdits.Session>) {
        if (busy) return
        busy = true; status.text = "Removing working copies…"; clearActions()
        progress.isIndeterminate = true; progress.visibility = View.VISIBLE
        Thread({
            val errors = mutableListOf<String>()
            items.forEach { item ->
                try { store.discardUnfinished(item) }
                catch (error: Exception) { errors.add("${item.name}: ${error.message ?: "could not remove"}") }
            }
            runOnUiThread {
                busy = false
                if (!isDestroyed && !isFinishing) {
                    showPending()
                    if (errors.isNotEmpty()) {
                        val dialog = CacheDialogs.builder(this).setTitle("Some edits were kept")
                            .setMessage(errors.joinToString("\n"))
                            .setPositiveButton("OK", null).create()
                        dialog.show(); CacheDialogs.style(dialog)
                    }
                }
            }
        }, "DiscardExternalEdits").start()
    }
    private fun launchEditor() {
        pendingLaunch = true
        if (busy) return
        pendingLaunch = false
        val item = session ?: return
        hideForReview()
        work("Preparing external program…") {
            store.reopen(item)
            val uri = store.uri(item)
            val selected = intent.getStringExtra(ExternalAppChooser.EXTERNAL_COMPONENT)
                ?.let(android.content.ComponentName::unflattenFromString)?.takeIf { it.packageName != packageName }
            val action = if (intent.action == Intent.ACTION_EDIT ||
                intent.getStringExtra(ExternalAppChooser.EXTERNAL_ACTION) == Intent.ACTION_EDIT) Intent.ACTION_EDIT else Intent.ACTION_VIEW
            val handoff = Intent(action).setDataAndType(uri, item.mime.ifBlank { "application/octet-stream" })
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK)
            handoff.clipData = android.content.ClipData.newRawUri(item.name, uri)
            val chooser = selected?.let { Intent(handoff).setComponent(it) } ?: ExternalAppChooser.create(this, handoff,
                if (action == Intent.ACTION_EDIT) "Edit ${item.name}" else "Open ${item.name}",
                ExternalAppDefaults.sourceKey(item.ref), item.name,
                intent.getBooleanExtra(ExternalAppChooser.FORCE_CHOOSER, false))
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                try {
                    awaitingEditor = true
                    editorPaused = false
                    // VIEW has no completion-result contract. A separate-task
                    // receiver may return CANCELLED before it has read the URI.
                    startActivity(chooser)
                    DiagnosticLog.record("external-edit.launched", "session=${item.id} mime=${item.mime} taskMode=external")
                } catch (error: Exception) {
                    awaitingEditor = false
                    showFailure(error)
                }
            }
        }
    }
    @Deprecated("Legacy result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 702 && resultCode == RESULT_OK && data?.data != null) {
            val target = data.data!!
            val name = pendingCopyName ?: session?.name ?: "edited-file"
            pendingCopyName = null
            confirmCopy(target, name)
        }
    }
    private fun complete(overwrite: Boolean) {
        val item = session ?: return
        work("Checking edited file…") {
            val changed = store.finish(item, overwrite, ::report)
            store.discard(item)
            runOnUiThread {
                Toast.makeText(this, if (changed) "Edited file saved to source" else "No local changes; source kept", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }
    private fun showFailure(error: Exception) {
        showAfterReview()
        if (session == null && CacheFailureUi.offerCopy(this, error, intent.data ?: Uri.EMPTY)) {
            showActions("The file could not fit in the cache. Change the limits and reopen it, or save a copy.")
            return
        }
        if (session == null) { showActions(error.message ?: "Could not open this file."); return }
        title.text = session!!.name
        status.text = error.message ?: "Operation failed. Your working copy is kept."
        progress.visibility = View.GONE
        clearActions()
        if (session?.let { runCatching { store.hasExternalTool(it) }.getOrDefault(false) } == true) {
            button("Recover working copy…") {
                val toolFile = session?.let { runCatching { store.externalToolFile(it) }.getOrNull() }
                val location = toolFile?.absolutePath ?: "~/.cache/infinifolder-edit/${session?.id}/"
                val dialog = CacheDialogs.builder(this).setTitle("Recover this session?")
                    .setMessage("Only continue after the Termux editor has closed. Its working copy is kept at $location. Check it before saving if the editor or transfer failed.")
                    .setPositiveButton("Editor is closed") { _, _ ->
                        work("Recovering edit session…") {
                            session?.let { item ->
                                if (toolFile != null) store.importExternalToolFile(item, toolFile)
                                else store.releaseExternalTool(item)
                            }
                            runOnUiThread { reviewChanges() }
                        }
                    }.setNegativeButton("Cancel", null).create()
                dialog.show(); CacheDialogs.style(dialog)
            }
            button("Keep for later") { finish() }
            return
        }
        if (session != null && (error is ExternalSourceConflict || generateSequence(error.cause) { it.cause }.any { it is ExternalSourceConflict })) {
            status.text = "The original file's contents changed at its storage location while you were editing. Your edited copy is kept."
            button("Save with a new name…") { newName() }
            button("Copy elsewhere…") { copyToFolder() }
            button("Overwrite original…") { confirmOverwrite() }
        } else button("Check again") { reviewChanges() }
        button("Keep for later") { finish() }
    }
    private fun confirmOverwrite() {
        val dialog = CacheDialogs.builder(this).setTitle("Overwrite source?")
            .setMessage("Replace the current source file with your edited copy?")
            .setPositiveButton("Overwrite") { _, _ -> complete(true) }.setNegativeButton("Cancel", null).create()
        dialog.show(); CacheDialogs.style(dialog)
    }
    private fun newName() {
        val item = session ?: return
        val builder = CacheDialogs.builder(this)
        val input = EditText(builder.context).apply { inputType = InputType.TYPE_CLASS_TEXT; setText(item.name) }
        val dialog = builder.setTitle("Save with a new name").setView(input)
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                try { StorageSafety.validateName(name) } catch (error: Exception) { input.error = error.message; return@setOnClickListener }
                if (name == item.name) { input.error = "Choose a different filename"; return@setOnClickListener }
                dialog.dismiss()
                Thread({
                    try {
                        val parent = store.parent(item) ?: throw IOException("The source folder is unavailable; copy to another folder instead")
                        runOnUiThread { confirmCopy(parent, name, "the original folder") }
                    } catch (error: Exception) {
                        runOnUiThread { if (!isFinishing && !isDestroyed) showFailure(error) }
                    }
                }, "ExternalEditCopyDestination").start()
            }
        }
        dialog.show(); CacheDialogs.style(dialog)
    }
    private fun copyToFolder() {
        pendingCopyName = session?.name
        startActivityForResult(io.github.gretchycat.infiniselect.StorageAccess.directoryIntent(this, writable = true), 702)
    }
    private fun confirmCopy(target: Uri, name: String, destinationDescription: String = "the selected folder") {
        val dialog = CacheDialogs.builder(this).setTitle("Save edited copy?")
            .setMessage("Save '$name' to $destinationDescription? Your original file and working edits will be kept until the copy succeeds.")
            .setNegativeButton("Cancel") { _, _ -> showActions("Copy cancelled. Your edits are kept.") }
            .setPositiveButton("Save copy") { _, _ -> copy(target, name) }
            .setOnCancelListener { showActions("Copy cancelled. Your edits are kept.") }
            .create()
        dialog.show(); CacheDialogs.style(dialog)
    }
    private fun copy(target: Uri, name: String) {
        val item = session ?: return
        work("Saving edited copy…") {
            store.copy(item, target, name, ::report)
            store.discard(item)
            runOnUiThread { Toast.makeText(this, "Edited copy saved", Toast.LENGTH_LONG).show(); finish() }
        }
    }
    private fun confirmDiscard() {
        val dialog = CacheDialogs.builder(this).setTitle("Discard working copy?")
            .setMessage("Discard these local edits? The source will not be changed.")
            .setPositiveButton("Discard") { _, _ -> work("Discarding working copy…") { session?.let(store::discard); runOnUiThread { finish() } } }
            .setNegativeButton("Keep", null).create()
        dialog.show(); CacheDialogs.style(dialog)
    }
    @Deprecated("Legacy Back")
    override fun onBackPressed() {
        if (busy) { Toast.makeText(this, "Please wait; the working copy is being checked or saved", Toast.LENGTH_SHORT).show(); return }
        // Returning to the browser never silently discards unsaved edits.
        returnToFileManager()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        session?.let { outState.putString("session", it.id) }
        outState.putString("copy_name", pendingCopyName)
        outState.putBoolean("awaiting_editor", awaitingEditor)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() {
        feedbackHandler.removeCallbacks(revealPreparation)
        ThemeManager.removeListener(this)
        super.onDestroy()
    }
}
