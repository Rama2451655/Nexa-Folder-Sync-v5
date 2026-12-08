package com.triovision.foldersync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.widget.CheckBox
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.triovision.foldersync.databinding.ActivityPickerBinding
import com.triovision.foldersync.databinding.ItemFolderCardBinding
import com.triovision.foldersync.databinding.ItemThisFolderBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Browses the phone's internal storage directly. Every sub-folder is a card with a tick box:
 * tick as many as you like (ticks are kept while you open folders), then press Done.
 */
class PickerActivity : AppCompatActivity() {

    private class Row(val file: File, val name: String, val isThis: Boolean)

    private lateinit var b: ActivityPickerBinding
    private val root: File = Environment.getExternalStorageDirectory()
    private val stack = ArrayList<File>()
    private val selected = LinkedHashMap<String, Sel>()
    private var rows: List<Row> = emptyList()
    private var loadJob: Job? = null
    private val adapter = Adapter()
    private lateinit var grid: GridLayoutManager
    private var started = false
    private val pickSourceMode by lazy { intent.getBooleanExtra("pick_source_mode", false) }

    private val accessLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { afterAccessAttempt() }
    private val legacyPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { afterAccessAttempt() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPickerBinding.inflate(layoutInflater)
        setContentView(b.root)

        SelectionStore.load(this).filter { it.tree == "file" }.forEach { selected[it.key] = it }

        grid = GridLayoutManager(this, spanCount())
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (rows.getOrNull(position)?.isThis == true) grid.spanCount else 1
        }
        b.rv.layoutManager = grid
        b.rv.adapter = adapter
        b.rv.itemAnimator = null
        b.rv.setHasFixedSize(true)
        b.rv.setItemViewCacheSize(20)
        // Staggered fade-up plays once per folder load (scheduled in load()), never while scrolling.
        b.rv.layoutAnimation = AnimationUtils.loadLayoutAnimation(this, R.anim.layout_fade_up)

        b.toolbar.setNavigationOnClickListener { goBack() }
        b.btnDone.setOnClickListener {
            if (pickSourceMode) {
                val chosen = selected.values.firstOrNull()?.docId ?: stack.last().absolutePath
                SourceSyncConfig.setSourcePath(this, chosen)
                setResult(RESULT_OK)
                finish()
            } else {
                finishWithSave()
            }
        }
        b.btnChange.visibility = View.GONE
        b.btnClear.setOnClickListener {
            selected.clear()
            adapter.notifyDataSetChanged()
            updateBar()
        }
        b.btnSelectAll.setOnClickListener { selectAllHere() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        updateBar()
        if (hasAccess()) begin() else requestAccess()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        grid.spanCount = spanCount()
    }

    private fun spanCount(): Int {
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return maxOf(2, (widthDp / 170f).toInt())
    }

    // ---------------- storage access ----------------

    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun requestAccess() {
        Toast.makeText(this, "Allow “All files access” for this app, then come back", Toast.LENGTH_LONG).show()
        if (Build.VERSION.SDK_INT >= 30) {
            val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            try {
                accessLauncher.launch(i)
            } catch (_: Exception) {
                accessLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyPermission.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun afterAccessAttempt() {
        if (hasAccess()) begin()
        else {
            Toast.makeText(this, "Storage access is needed to list your folders", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun begin() {
        if (started) return
        started = true
        stack.clear()
        stack.add(root)
        load()
    }

    // ---------------- navigation ----------------

    private fun goBack() {
        if (stack.size > 1) {
            stack.removeAt(stack.lastIndex)
            load()
        } else {
            finishWithSave()
        }
    }

    private fun open(row: Row) {
        stack.add(row.file)
        load()
    }

    private fun finishWithSave() {
        SelectionStore.save(this, SelectionStore.prune(selected.values.toList()))
        setResult(RESULT_OK)
        finish()
    }

    private fun levelName(f: File) = if (f == root) "Internal storage" else f.name

    private fun load() {
        if (stack.isEmpty()) return
        val level = stack.last()
        b.toolbar.title = levelName(level)
        b.toolbar.subtitle = stack.joinToString(" › ") { levelName(it) }
        b.loading.visibility = View.VISIBLE
        b.tvEmpty.visibility = View.GONE
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val dirs = withContext(Dispatchers.IO) {
                (level.listFiles() ?: emptyArray())
                    .filter { it.isDirectory && !it.name.startsWith(".") }
                    .sortedBy { it.name.lowercase() }
            }
            val list = ArrayList<Row>()
            if (level != root) list.add(Row(level, level.name, true))
            for (d in dirs) list.add(Row(d, d.name, false))
            rows = list
            adapter.notifyDataSetChanged()
            b.rv.scrollToPosition(0)
            b.rv.scheduleLayoutAnimation()
            b.loading.visibility = View.GONE
            b.tvEmpty.visibility = if (dirs.isEmpty()) View.VISIBLE else View.GONE
            updateBar()
        }
    }

    // ---------------- selection ----------------

    /** True when a folder above this row is already ticked (so everything below is included). */
    private fun isInherited(row: Row): Boolean {
        val above = if (row.isThis) stack.subList(0, stack.size - 1) else stack
        return above.any { selected.containsKey(it.absolutePath) }
    }

    private fun setSelected(row: Row, on: Boolean) {
        val path = row.file.absolutePath
        if (pickSourceMode) {
            selected.clear()
            if (on) selected[path] = Sel("file", path, row.name, path)
            adapter.notifyDataSetChanged()
        } else {
            if (on) selected[path] = Sel("file", path, row.name, path) else selected.remove(path)
        }
    }

    private fun selectAllHere() {
        if (stack.any { selected.containsKey(it.absolutePath) }) {
            Toast.makeText(this, "This whole folder is already selected", Toast.LENGTH_SHORT).show()
            return
        }
        rows.filter { !it.isThis }.forEach { setSelected(it, true) }
        adapter.notifyDataSetChanged()
        updateBar()
    }

    private fun updateBar() {
        val n = selected.size
        b.tvCount.text = when (n) {
            0 -> "Nothing selected"
            1 -> "1 folder selected"
            else -> "$n folders selected"
        }
    }

    private val primaryColor by lazy { MaterialColors.getColor(b.root, com.google.android.material.R.attr.colorPrimary) }
    private val surfaceColor by lazy { MaterialColors.getColor(b.root, com.google.android.material.R.attr.colorSurface) }
    private val selColor by lazy { getColor(R.color.sel_bg) }
    private val strokeColor by lazy { getColor(R.color.card_stroke) }
    private val stroke1 by lazy { resources.displayMetrics.density.toInt().coerceAtLeast(1) }
    private val stroke2 by lazy { stroke1 * 2 }
    private val boxTint by lazy {
        ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(primaryColor, getColor(R.color.text_secondary))
        )
    }

    private fun styleCard(card: MaterialCardView, checked: Boolean) {
        card.strokeWidth = if (checked) stroke2 else stroke1
        card.strokeColor = if (checked) primaryColor else strokeColor
        card.setCardBackgroundColor(if (checked) selColor else surfaceColor)
    }

    /** Always draw a clearly visible box and tick. */
    private fun tintBox(cb: CheckBox, checked: Boolean) {
        cb.buttonTintList = boxTint
        cb.isChecked = checked
        cb.jumpDrawablesToCurrentState()   // no tick animation replay when a card is recycled
    }

    private fun toggle(row: Row, position: Int) {
        if (isInherited(row)) {
            Toast.makeText(this, "Included because a parent folder is ticked", Toast.LENGTH_SHORT).show()
        } else {
            setSelected(row, !selected.containsKey(row.file.absolutePath))
        }
        if (position != RecyclerView.NO_POSITION) adapter.notifyItemChanged(position)
        updateBar()
    }

    // ---------------- list ----------------

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) = if (rows[position].isThis) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == 0) ThisVH(ItemThisFolderBinding.inflate(layoutInflater, parent, false))
            else FolderVH(ItemFolderCardBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            when (holder) {
                is ThisVH -> holder.bind(row)
                is FolderVH -> holder.bind(row)
            }
        }
    }

    private inner class FolderVH(private val v: ItemFolderCardBinding) : RecyclerView.ViewHolder(v.root) {
        fun bind(row: Row) {
            val inherited = isInherited(row)
            val checked = inherited || selected.containsKey(row.file.absolutePath)
            v.tvName.text = row.name
            v.cb.alpha = if (inherited) 0.5f else 1f
            styleCard(v.card, checked)
            tintBox(v.cb, checked)
            // Recycled views may have been caught mid-animation: always start from a clean state.
            v.card.animate().cancel()
            v.card.scaleX = 1f
            v.card.scaleY = 1f
            v.card.alpha = 1f
            v.card.setOnClickListener {
                v.card.animate().cancel()
                v.card.animate().scaleX(0.96f).scaleY(0.96f).setDuration(70).withEndAction {
                    v.card.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }.start()
                toggle(row, bindingAdapterPosition)
            }
            v.btnOpen.setOnClickListener { open(row) }
        }
    }

    private inner class ThisVH(private val v: ItemThisFolderBinding) : RecyclerView.ViewHolder(v.root) {
        fun bind(row: Row) {
            val inherited = isInherited(row)
            val checked = inherited || selected.containsKey(row.file.absolutePath)
            v.tvTitle.text = row.name
            v.cb.alpha = if (inherited) 0.5f else 1f
            styleCard(v.card, checked)
            tintBox(v.cb, checked)
            v.card.setOnClickListener { toggle(row, bindingAdapterPosition) }
        }
    }
}
