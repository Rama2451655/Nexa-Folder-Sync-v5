package com.triovision.foldersync

import android.Manifest
import android.animation.ObjectAnimator
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.triovision.foldersync.databinding.ActivityMainBinding
import com.triovision.foldersync.databinding.RowDuplicateGroupBinding
import com.triovision.foldersync.databinding.RowDuplicateItemBinding
import com.triovision.foldersync.databinding.RowFolderBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private companion object {
        const val DUP_PAGE = 20          // duplicate groups drawn at a time (keeps the screen smooth)
        const val IDLE_POLL_MS = 800L    // UI refresh while nothing is uploading
        const val BUSY_POLL_MS = 300L    // UI refresh while uploading
    }

    private lateinit var b: ActivityMainBinding
    private lateinit var store: TokenStore
    private lateinit var auth: AuthManager
    private lateinit var graph: GraphClient

    private var selections: List<Sel> = emptyList()
    private var busy = false
    private var dupBusy = false
    private var onDupTab = false
    private var shownLog: String = ""
    private var lastStatus = ""
    private var lastStats = ""
    private var lastProgress = -1
    private var handledAlertSeq = UploadHub.alertSeq.get()
    private var logoPulseAnim: ObjectAnimator? = null

    private var lastScannedImages: List<RemoteImageItem> = emptyList()
    private var dupGroups: List<DuplicateGroup> = emptyList()
    private var dupShown = 0
    private var thumbJob: Job? = null
    private var pathJob: Job? = null

    private val folderCounts = HashMap<String, Int>()        // folder path -> file count (read once)
    private val animatedFolderKeys = HashSet<String>()       // rows that already played their entrance
    private val easeOut = PathInterpolator(0.2f, 0f, 0f, 1f)

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { launchService() }

    private val pickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { reloadSelections() }

    private val sourcePickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            b.etSourcePath.setText(SourceSyncConfig.getSourcePath(this))
            updatePathPills()
            if (SourceSyncConfig.isAutoSyncEnabled(this)) {
                AutoSyncWorker.schedule(this)
            }
        }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        val core = Core.get(this)
        store = core.store
        auth = core.auth
        graph = core.graph

        animateEntrance()
        attachPressBounce(
            b.btnSignIn, b.btnSignOut, b.btnEditPaths, b.btnBrowseSource,
            b.btnPaste, b.btnCheck, b.btnSelectFolders, b.btnUpload, b.btnCancel,
            b.tabSyncBtn, b.tabDuplicatesBtn, b.btnDupPaste, b.btnScanDuplicates
        )

        val savedDest = prefs.getString("dest", "").orEmpty()
        b.etSourcePath.setText(SourceSyncConfig.getSourcePath(this))
        b.etPath.setText(savedDest)
        b.etDupPath.setText(savedDest)
        b.swAutoSync.isChecked = SourceSyncConfig.isAutoSyncEnabled(this)

        b.tabSyncBtn.setOnClickListener { switchTab(showDuplicates = false) }
        b.tabDuplicatesBtn.setOnClickListener {
            if (b.etDupPath.text.isNullOrBlank()) {
                b.etDupPath.setText(b.etPath.text?.toString().orEmpty())
            }
            switchTab(showDuplicates = true)
        }

        b.btnDupPaste.setOnClickListener { pasteDupPath() }
        b.btnScanDuplicates.setOnClickListener { scanForDuplicates() }

        b.btnEditPaths.setOnClickListener {
            val opening = b.llPathEditor.visibility != View.VISIBLE
            // Smooth expand/collapse of just this card.
            TransitionManager.beginDelayedTransition(
                b.cardDest,
                AutoTransition().setDuration(220).setInterpolator(easeOut)
            )
            b.llPathEditor.visibility = if (opening) View.VISIBLE else View.GONE
            b.btnEditPaths.text = if (opening) "Done" else "Edit"
        }

        // Typing only refreshes the cheap pills at once; saving + redrawing the folder list is debounced.
        b.etSourcePath.doAfterTextChanged {
            updatePathPills()
            schedulePathSave()
        }
        b.etPath.doAfterTextChanged {
            updatePathPills()
            schedulePathSave()
        }
        updatePathPills()

        fun updateAutoSyncUI(enabled: Boolean) {
            b.tvAutoSyncTitle.text = if (enabled) "Auto-Sync Active" else "Auto-Sync Paused"
            b.tvAutoSyncInfo.text = if (enabled)
                "New folders & updated photos sync automatically"
            else
                "Turn ON to sync new folders & updated photos automatically"
            b.tvLanesPill.text = if (enabled)
                "●  Watching 16 lanes • Up to date"
            else
                "○  16 lanes idle • Auto-Sync off"
            b.tvLanesPill.setTextColor(if (enabled) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
        }
        updateAutoSyncUI(b.swAutoSync.isChecked)

        b.swAutoSync.setOnCheckedChangeListener { _, enabled ->
            flushPaths()
            SourceSyncConfig.setAutoSyncEnabled(this, enabled)
            updateAutoSyncUI(enabled)
            if (enabled) {
                ensureStorageAccessForAutoSync()
                AutoSyncWorker.schedule(this)
                showActivity()
                status("Auto-Sync ON: watching ${SourceSyncConfig.getSourcePath(this)} for new folders & updated photos.")
            } else {
                AutoSyncWorker.cancel(this)
                showActivity()
                status("Auto-Sync OFF: background sync stopped.")
            }
        }

        b.btnSignIn.setOnClickListener { auth.signIn(this) }
        b.btnSignOut.setOnClickListener {
            auth.signOut()
            AutoSyncWorker.cancel(this)
            b.swAutoSync.isChecked = false
            updateControls()
            status("Signed out.")
        }
        b.btnBrowseSource.setOnClickListener {
            val intent = Intent(this, PickerActivity::class.java).putExtra("pick_source_mode", true)
            sourcePickerLauncher.launch(intent)
        }
        b.btnPaste.setOnClickListener { pastePath() }
        b.btnCheck.setOnClickListener { checkPath() }
        b.btnSelectFolders.setOnClickListener {
            pickerLauncher.launch(Intent(this, PickerActivity::class.java))
        }
        b.btnUpload.setOnClickListener { startUpload() }
        b.btnCancel.setOnClickListener {
            startService(Intent(this, UploadService::class.java).setAction(UploadService.ACTION_CANCEL))
        }

        if (SourceSyncConfig.isAutoSyncEnabled(this) && auth.isSignedIn()) {
            AutoSyncWorker.schedule(this)
        }

        reloadSelections()
        handleIntent(intent)
        updateControls()

        // Adaptive refresh: fast only while uploading, slow when idle (was a fixed 150 ms loop).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    render()
                    delay(if (UploadHub.running) BUSY_POLL_MS else IDLE_POLL_MS)
                }
            }
        }
    }

    // ---------------- debounced path saving ----------------

    private fun schedulePathSave() {
        pathJob?.cancel()
        pathJob = lifecycleScope.launch {
            delay(280)
            flushPaths()
            renderFolders()
        }
    }

    /** Writes the two path fields to settings right now (also used before leaving the screen). */
    private fun flushPaths() {
        pathJob?.cancel()
        SourceSyncConfig.setSourcePath(this, b.etSourcePath.text?.toString().orEmpty())
        SourceSyncConfig.setDestPath(this, b.etPath.text?.toString().orEmpty())
    }

    // ---------------- tabs ----------------

    private fun switchTab(showDuplicates: Boolean) {
        if (showDuplicates == onDupTab) return
        onDupTab = showDuplicates

        b.tabSyncBtn.setBackgroundResource(if (!showDuplicates) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive)
        b.tabDuplicatesBtn.setBackgroundResource(if (showDuplicates) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive)

        b.tvTabSync.setTextColor(if (!showDuplicates) 0xFFF8FAFC.toInt() else 0xFF94A3B8.toInt())
        b.ivTabSync.setColorFilter(if (!showDuplicates) 0xFF22D3EE.toInt() else 0xFF94A3B8.toInt())

        b.tvTabDup.setTextColor(if (showDuplicates) 0xFFF8FAFC.toInt() else 0xFF94A3B8.toInt())
        b.ivTabDup.setColorFilter(if (showDuplicates) 0xFF22D3EE.toInt() else 0xFF94A3B8.toInt())

        val outView = if (showDuplicates) b.layoutSyncTab else b.layoutDuplicatesTab
        val inView = if (showDuplicates) b.layoutDuplicatesTab else b.layoutSyncTab
        outView.animate().cancel()
        inView.animate().cancel()
        outView.visibility = View.GONE
        inView.alpha = 0f
        inView.translationY = dp(10f)
        inView.visibility = View.VISIBLE
        inView.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(easeOut).withLayer().start()
    }

    override fun onResume() {
        super.onResume()
        UploadHub.isAppOpen = true
        handledAlertSeq = UploadHub.alertSeq.get()
        logoPulseAnim?.resume()
        reloadSelections()
    }

    override fun onPause() {
        UploadHub.isAppOpen = false
        flushPaths()                 // never lose an edit that was still waiting for the debounce
        logoPulseAnim?.pause()       // no animation frames while the screen is not visible
        super.onPause()
    }

    override fun onDestroy() {
        logoPulseAnim?.cancel()
        logoPulseAnim = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun ensureStorageAccessForAutoSync() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            toast("Grant 'All files access' so Auto-Sync can detect new folders & photos")
            val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            try {
                startActivity(i)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    // ---------------- Duplicate Image Finder ----------------

    private fun pasteDupPath() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) toast("Clipboard is empty") else b.etDupPath.setText(normalizeRemotePath(text))
    }

    private fun scanForDuplicates() {
        if (!auth.isSignedIn()) {
            toast("Sign in to OneDrive first")
            return
        }
        if (dupBusy) return
        val remotePath = normalizeRemotePath(b.etDupPath.text?.toString().orEmpty())
        b.etDupPath.setText(remotePath)

        dupBusy = true
        b.btnScanDuplicates.isEnabled = false
        b.progressDup.visibility = View.VISIBLE
        resetThumbJob()
        b.llDuplicateGroups.removeAllViews()
        b.tvDupStatus.text = "Scanning OneDrive/${if (remotePath.isEmpty()) "(root)" else remotePath} and all subfolders…"

        lifecycleScope.launch {
            try {
                var lastUi = 0L
                val images = graph.scanImagesRecursive(remotePath) { folders, imgs ->
                    // Folders are read in parallel now, so limit UI updates to ~4 per second.
                    val now = SystemClock.uptimeMillis()
                    if (now - lastUi >= 250) {
                        lastUi = now
                        runOnUiThread {
                            b.tvDupStatus.text = "Scanned $folders folder(s) • $imgs image(s) found…"
                        }
                    }
                }
                lastScannedImages = images
                val groups = withContext(Dispatchers.Default) {
                    DuplicateFinder.findDuplicates(images)
                }
                renderDuplicateGroups(images.size, groups)
            } catch (e: Exception) {
                b.tvDupStatus.text = "Scan failed: ${e.message}"
            } finally {
                dupBusy = false
                b.btnScanDuplicates.isEnabled = true
                b.progressDup.visibility = View.GONE
            }
        }
    }

    private fun resetThumbJob() {
        thumbJob?.cancel()
        thumbJob = SupervisorJob(lifecycleScope.coroutineContext[Job])
    }

    private fun renderDuplicateGroups(totalImages: Int, groups: List<DuplicateGroup>, keepShown: Int = 0) {
        dupGroups = groups
        resetThumbJob()
        b.llDuplicateGroups.removeAllViews()
        dupShown = 0
        if (groups.isEmpty()) {
            b.tvDupStatus.text = "✓ Scanned $totalImages image(s) across all subfolders — no duplicates or copy names found."
            return
        }
        val totalDupFiles = groups.sumOf { it.items.size }
        b.tvDupStatus.text = "Found ${groups.size} duplicate group(s) ($totalDupFiles files) out of $totalImages image(s)."
        // Only a page of groups is built at a time: hundreds of inflated rows would freeze the screen.
        appendDuplicateGroups(maxOf(DUP_PAGE, keepShown))
    }

    private fun appendDuplicateGroups(count: Int) {
        b.llDuplicateGroups.findViewWithTag<View>("more")?.let { b.llDuplicateGroups.removeView(it) }
        val end = minOf(dupGroups.size, dupShown + count)

        for (idx in dupShown until end) {
            val group = dupGroups[idx]
            val gView = RowDuplicateGroupBinding.inflate(layoutInflater, b.llDuplicateGroups, false)
            gView.tvGroupTitle.text = group.title
            gView.tvGroupBadge.text = "${group.items.size} copies"
            val sampleSize = Formatter.formatFileSize(this, group.items.first().size)
            gView.tvGroupMeta.text = "${group.reason}  •  $sampleSize each"

            for (item in group.items) {
                val itemRow = RowDuplicateItemBinding.inflate(layoutInflater, gView.llGroupItems, false)
                val sizeLabel = Formatter.formatFileSize(this, item.size)
                itemRow.tvDupFileName.text = item.name
                itemRow.tvDupFolderPath.text = "📁 Folder: ${item.folderPath}"
                itemRow.tvDupFullPath.text = "${item.fullPath}  •  $sizeLabel"

                // Thumbnails load 4 at a time and are cached; the job is cancelled when the list is redrawn.
                lifecycleScope.launch(thumbJob ?: SupervisorJob()) {
                    val bmp = graph.fetchThumbnailBitmap(item.id)
                    if (bmp != null) {
                        itemRow.ivDupThumb.setPadding(0, 0, 0, 0)
                        itemRow.ivDupThumb.scaleType = ImageView.ScaleType.CENTER_CROP
                        itemRow.ivDupThumb.alpha = 0f
                        itemRow.ivDupThumb.setImageBitmap(bmp)
                        itemRow.ivDupThumb.animate().alpha(1f).setDuration(180).start()
                    }
                }

                itemRow.root.setOnClickListener { showDuplicatePreviewDialog(item, sizeLabel) }
                itemRow.btnDeleteDup.setOnClickListener { confirmAndDeleteDuplicate(item) }
                gView.llGroupItems.addView(itemRow.root)
            }

            // Only the first few new groups are animated (staggered); the rest just appear.
            val k = idx - dupShown
            if (k < 8) {
                gView.root.alpha = 0f
                gView.root.translationY = dp(12f)
                gView.root.animate().alpha(1f).translationY(0f)
                    .setStartDelay(k * 40L).setDuration(240).setInterpolator(easeOut).withLayer().start()
            }
            b.llDuplicateGroups.addView(gView.root)
        }
        dupShown = end

        if (dupShown < dupGroups.size) {
            val remaining = dupGroups.size - dupShown
            val more = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                tag = "more"
                text = "Show more ($remaining remaining)"
                setAllCaps(false)
                setTextColor(0xFFF8FAFC.toInt())
                cornerRadius = dp(12f).toInt()
                strokeColor = ColorStateList.valueOf(0xFF334155.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12f).toInt() }
                setOnClickListener { appendDuplicateGroups(DUP_PAGE) }
            }
            b.llDuplicateGroups.addView(more)
        }
    }

    private fun showDuplicatePreviewDialog(item: RemoteImageItem, sizeLabel: String) {
        val pad = dp(12f).toInt()
        val preview = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = dp(260f).toInt()
            setPadding(pad, pad, pad, pad / 2)
            setImageResource(R.drawable.ic_image_placeholder)
        }
        lifecycleScope.launch {
            val bmp = graph.fetchThumbnailBitmap(item.id, "medium")
            if (bmp != null) preview.setImageBitmap(bmp)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setMessage("Folder: ${item.folderPath}\nFull Path: ${item.fullPath}\nSize: $sizeLabel")
            .setView(preview)
            .setNegativeButton("Close", null)
            .setPositiveButton("Delete Copy") { _, _ -> confirmAndDeleteDuplicate(item) }
            .show()
    }

    private fun confirmAndDeleteDuplicate(item: RemoteImageItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Duplicate Image?")
            .setMessage("Delete “${item.name}” from ${item.folderPath} on OneDrive?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    try {
                        b.progressDup.visibility = View.VISIBLE
                        graph.deleteItem(item.id)
                        lastScannedImages = lastScannedImages.filterNot { it.id == item.id }
                        val updated = withContext(Dispatchers.Default) {
                            DuplicateFinder.findDuplicates(lastScannedImages)
                        }
                        // Keep the same number of groups on screen instead of jumping back to the top page.
                        renderDuplicateGroups(lastScannedImages.size, updated, keepShown = dupShown)
                        toast("Deleted ${item.name}")
                    } catch (e: Exception) {
                        toast("Delete failed: ${e.message}")
                    } finally {
                        b.progressDup.visibility = View.GONE
                    }
                }
            }
            .show()
    }

    // ---------------- animations ----------------

    private fun animateEntrance() {
        val views = listOf(b.headerContainer, b.cardDest, b.cardAutoSync, b.cardFolders)
        views.forEachIndexed { idx, v ->
            v.alpha = 0f
            v.translationY = dp(20f)
            v.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(idx * 60L)
                .setDuration(380)
                .setInterpolator(easeOut)
                .withLayer()          // drawn once into a GPU layer: much smoother on busy cards
                .start()
        }
    }

    private fun attachPressBounce(vararg views: View) {
        for (v in views) {
            v.setOnTouchListener { view, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        view.animate().cancel()
                        view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90)
                            .setInterpolator(DecelerateInterpolator()).start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.animate().cancel()
                        view.animate().scaleX(1f).scaleY(1f).setDuration(170)
                            .setInterpolator(OvershootInterpolator(1.6f)).start()
                    }
                }
                false
            }
        }
    }

    private fun setUploadPulse(active: Boolean) {
        if (active) {
            b.tvLanesPill.text = "●  Syncing across 16 parallel lanes…"
            if (logoPulseAnim == null) {
                b.ivHeroLogo.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                logoPulseAnim = ObjectAnimator.ofFloat(b.ivHeroLogo, View.TRANSLATION_Y, 0f, -dp(4f)).apply {
                    duration = 900
                    repeatMode = ObjectAnimator.REVERSE
                    repeatCount = ObjectAnimator.INFINITE
                    interpolator = AccelerateDecelerateInterpolator()
                    start()
                }
            }
        } else {
            logoPulseAnim?.cancel()
            logoPulseAnim = null
            b.ivHeroLogo.setLayerType(View.LAYER_TYPE_NONE, null)
            b.ivHeroLogo.animate().translationY(0f).setDuration(200).start()
            b.tvLanesPill.text = if (b.swAutoSync.isChecked)
                "●  Watching 16 lanes • Up to date"
            else
                "○  16 lanes idle • Auto-Sync off"
        }
    }

    /** Cross-fades between the Sync Now and Cancel buttons instead of flipping them instantly. */
    private fun swapButtons(show: View, hide: View, showAlpha: Float) {
        hide.animate().cancel()
        hide.visibility = View.GONE
        hide.alpha = 1f
        show.animate().cancel()
        show.alpha = 0f
        show.scaleX = 0.96f
        show.scaleY = 0.96f
        show.visibility = View.VISIBLE
        show.animate().alpha(showAlpha).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(easeOut).start()
    }

    // ---------------- sign-in ----------------

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "folderbridge" || data.host != "auth") return
        intent.data = null
        if (!auth.hasPendingSignIn()) return
        lifecycleScope.launch {
            showActivity()
            status("Finishing sign-in…")
            try {
                auth.handleRedirect(data)
                store.userName = try { graph.me() } catch (_: Exception) { null }
                status("Connected to OneDrive.")
                if (SourceSyncConfig.isAutoSyncEnabled(this@MainActivity)) {
                    AutoSyncWorker.schedule(this@MainActivity)
                }
            } catch (e: Exception) {
                status("Sign-in failed: ${e.message}")
            }
            updateControls()
        }
    }

    // ---------------- destination & source paths ----------------

    private fun pastePath() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) toast("Clipboard is empty") else b.etPath.setText(normalizeRemotePath(text))
    }

    private fun checkPath() {
        val path = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(path)
        lifecycleScope.launch {
            showActivity()
            status("Checking OneDrive path…")
            try {
                status(
                    when (graph.checkFolder(path)) {
                        FolderState.EXISTS -> "✓ Folder exists in OneDrive."
                        FolderState.MISSING -> "Folder will be created automatically on sync."
                        FolderState.IS_FILE -> "That path is a file, not a folder."
                    }
                )
            } catch (e: Exception) {
                status("Could not check path: ${e.message}")
            }
        }
    }

    private fun updatePathPills() {
        val srcDir = SourceSyncConfig.resolveSourceDir(b.etSourcePath.text?.toString().orEmpty())
        val p = normalizeRemotePath(b.etPath.text?.toString().orEmpty())
        b.tvSourcePill.text = "📁 Source: /${srcDir.name}"
        b.tvTargetPill.text = if (p.isEmpty()) "☁ Target: /OneDrive" else "☁ Target: /OneDrive/$p"
    }

    // ---------------- monitored folders ----------------

    private fun reloadSelections() {
        selections = SelectionStore.load(this)
        renderFolders()
        if (!busy) releaseUnusedGrants()
    }

    private fun renderFolders() {
        val dest = normalizeRemotePath(b.etPath.text?.toString().orEmpty())
        b.llFolders.removeAllViews()
        val shown = SelectionStore.prune(selections)
        b.tvMonitoredHeader.text = "Monitored Folders (${shown.size})"
        b.tvFolderSummary.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        if (shown.isEmpty()) {
            b.tvFolderSummary.text = "No folders queued. Tap “+ Add” to select folders to upload."
            animatedFolderKeys.clear()
        }
        var newRows = 0
        for (s in shown) {
            val row = RowFolderBinding.inflate(layoutInflater, b.llFolders, false)
            row.tvFolderName.text = s.name
            val targetPath = joinPath(dest, sanitizeName(s.name))

            fun subText(count: Int?): String =
                if (count == null) "→ OneDrive/$targetPath" else "$count files  •  → OneDrive/$targetPath"

            val cached = folderCounts[s.docId]
            row.tvFolderSub.text = subText(cached)
            if (cached == null && s.tree == "file") {
                // Counted once on the IO pool and remembered (was: re-listed on every redraw).
                lifecycleScope.launch {
                    val count = withContext(Dispatchers.IO) {
                        File(s.docId).listFiles()?.count { it.isFile && !it.name.startsWith(".") } ?: 0
                    }
                    folderCounts[s.docId] = count
                    row.tvFolderSub.text = subText(count)
                }
            }

            row.btnRemove.setOnClickListener {
                if (busy) return@setOnClickListener
                row.root.animate().alpha(0f).translationX(dp(40f)).setDuration(170).withEndAction {
                    selections = selections.filter { it.key != s.key }
                    SelectionStore.save(this, selections)
                    animatedFolderKeys.remove(s.key)
                    renderFolders()
                }.start()
            }

            // Entrance only for rows that are new; rows already on screen are not re-animated.
            if (animatedFolderKeys.add(s.key)) {
                row.root.alpha = 0f
                row.root.translationX = -dp(12f)
                row.root.animate().alpha(1f).translationX(0f)
                    .setStartDelay(minOf(newRows, 8) * 35L).setDuration(240).setInterpolator(easeOut).start()
                newRows++
            }
            b.llFolders.addView(row.root)
        }
        updateControls()
    }

    private fun releaseUnusedGrants() {
        val used = selections.map { it.tree }.toMutableSet()
        SelectionStore.lastRoot(this)?.let { used.add(it.toString()) }
        for (p in contentResolver.persistedUriPermissions) {
            if (p.uri.toString() !in used) {
                try {
                    contentResolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
            }
        }
    }

    // ---------------- sync / upload ----------------

    private fun startUpload() {
        if (!auth.isSignedIn()) { toast("Sign in to OneDrive first"); return }
        if (UploadHub.running) return

        flushPaths()
        val srcRaw = b.etSourcePath.text?.toString().orEmpty()
        val dest = normalizeRemotePath(b.etPath.text.toString())
        if (b.etPath.text?.toString() != dest) b.etPath.setText(dest)
        SourceSyncConfig.setDestPath(this, dest)

        val activeSels = SelectionStore.prune(selections)
        if (activeSels.isEmpty()) {
            val srcDir = SourceSyncConfig.resolveSourceDir(srcRaw)
            if (!srcDir.exists() || !srcDir.isDirectory) {
                toast("Enter a valid Source Path or tap + Add")
                return
            }
            val srcSel = listOf(Sel("file", srcDir.absolutePath, srcDir.name, srcDir.absolutePath))
            SelectionStore.save(this, srcSel)
            selections = srcSel
            renderFolders()
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchService()
        }
    }

    private fun launchService() {
        UploadHub.prepare()
        try {
            ContextCompat.startForegroundService(this, Intent(this, UploadService::class.java))
        } catch (e: Exception) {
            UploadHub.running = false
            UploadHub.message = "Could not start the sync service: ${e.message}"
        }
        render()
    }

    private fun render() {
        val hub = UploadHub
        val running = hub.running
        if (running != busy) {
            setBusy(running)
            setUploadPulse(running)
        }
        if (!running && hub.finishedClean) {
            hub.finishedClean = false
            reloadSelections()
        }
        val latestSeq = hub.alertSeq.get()
        if (latestSeq != handledAlertSeq) {
            handledAlertSeq = latestSeq
            if (hub.isAppOpen && !isFinishing && !isDestroyed) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(hub.alertTitle.ifEmpty { "Upload Complete" })
                    .setMessage(hub.alertBody)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
        val up = hub.uploader
        if (up == null) {
            if (running) {
                showActivity()
                status("Starting sync…")
                setIndeterminate(true)
            } else if (hub.message.isNotEmpty()) {
                showActivity()
                status(hub.message)
            }
            return
        }
        showActivity()
        // The log string object is replaced only when lines were added, so an identity check is enough.
        if (hub.logText !== shownLog) {
            shownLog = hub.logText
            b.tvLog.text = shownLog
        }
        val plan = hub.plan
        if (plan == null) {
            status(if (up.scanned.get() > 0) "${up.stage} ${up.scanned.get()} files found" else up.stage)
            setIndeterminate(true)
            return
        }
        setIndeterminate(false)
        val total = plan.totalBytes
        val done = up.doneBytes.get()
        val processed = up.doneFiles.get() + up.failed.get()
        val permille = if (total > 0) (done * 1000 / total).toInt() else (processed * 1000 / maxOf(1, plan.files.size))
        val clamped = permille.coerceIn(0, 1000)
        // Touch the progress bar only when the value really moved (each call restarts its animation).
        if (running && clamped != lastProgress) {
            lastProgress = clamped
            b.progress.setProgressCompat(clamped, true)
        }
        val speed = hub.speed
        val sp = Formatter.formatFileSize(this, speed.toLong()) + "/s"
        val remaining = total - done
        val eta = if (running && speed > 1.0 && remaining > 0) "  ·  ETA ${formatTime(remaining / speed)}" else ""
        val stats = "$processed / ${plan.files.size} files  ·  ${Formatter.formatFileSize(this, done)} / ${Formatter.formatFileSize(this, total)}  ·  $sp$eta"
        if (b.tvStats.visibility != View.VISIBLE) b.tvStats.visibility = View.VISIBLE
        if (stats != lastStats) {
            lastStats = stats
            b.tvStats.text = stats
        }
        status(if (running) "${up.stage} (runs in background)" else hub.message)
    }

    private fun setIndeterminate(on: Boolean) {
        if (b.progress.isIndeterminate != on) b.progress.isIndeterminate = on
    }

    private fun setBusy(value: Boolean) {
        busy = value
        b.progress.visibility = if (value) View.VISIBLE else View.GONE
        if (value) {
            b.tvStats.visibility = View.GONE
            lastStats = ""
            lastProgress = -1
            b.progress.setProgressCompat(0, false)
        }
        updateControls()
    }

    private fun updateControls() {
        val signedIn = auth.isSignedIn()
        val count = SelectionStore.prune(selections).size
        val hasSource = b.etSourcePath.text?.toString()?.trim()?.isNotEmpty() == true
        b.tvAccount.text = if (signedIn) "● OneDrive Connected" else "○ Not signed in"
        b.tvAccount.setTextColor(if (signedIn) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
        b.btnSignIn.visibility = if (signedIn) View.GONE else View.VISIBLE
        b.btnSignOut.visibility = if (signedIn) View.VISIBLE else View.GONE
        b.btnSignOut.isEnabled = !busy
        b.btnUpload.text = "Sync Now"
        b.btnUpload.isEnabled = signedIn && !busy && (count > 0 || hasSource)
        val upAlpha = if (b.btnUpload.isEnabled) 1f else 0.55f

        val cancelShown = b.btnCancel.visibility == View.VISIBLE
        if (busy != cancelShown) {
            if (busy) swapButtons(b.btnCancel, b.btnUpload, 1f) else swapButtons(b.btnUpload, b.btnCancel, upAlpha)
        } else if (!busy) {
            b.btnUpload.alpha = upAlpha
        }

        b.btnSelectFolders.isEnabled = !busy
        b.btnEditPaths.isEnabled = !busy
        b.btnBrowseSource.isEnabled = !busy
        b.btnCheck.isEnabled = signedIn && !busy
        b.etSourcePath.isEnabled = !busy
        b.etPath.isEnabled = !busy
        b.swAutoSync.isEnabled = signedIn && !busy
        b.btnScanDuplicates.isEnabled = signedIn && !dupBusy
    }

    private fun showActivity() {
        if (b.cardActivity.visibility != View.VISIBLE) {
            b.cardActivity.alpha = 0f
            b.cardActivity.translationY = dp(14f)
            b.cardActivity.visibility = View.VISIBLE
            b.cardActivity.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(easeOut).start()
        }
    }

    private fun status(s: String) {
        if (s != lastStatus) {
            lastStatus = s
            b.tvStatus.text = s
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
