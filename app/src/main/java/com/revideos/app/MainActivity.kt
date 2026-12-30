package com.revideos.app

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.max

private data class VideoEntry(val uri: Uri, val name: String, val durationMs: Long)
private data class StorySegment(
    val id: Long,
    val videoIndex: Int,
    val videoName: String,
    val startMs: Long,
    val endMs: Long,
    var thumbnail: Bitmap? = null
)

class MainActivity : ComponentActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var emptyLabel: TextView
    private lateinit var grid: RecyclerView
    private lateinit var adapter: StoryboardAdapter
    private val videos = mutableListOf<VideoEntry>()
    private val segments = mutableListOf<StorySegment>()
    private val thumbExecutor = Executors.newFixedThreadPool(3)
    private val thumbJobs = mutableListOf<Future<*>>()
    private var nextSegmentId = 1L
    private var activeVideoIndex = -1
    private var selectedExportMode = ExportMode.COPY
    private var storyboardColumns = 5
    private val normalStoryboardSlots = 120

    private enum class ExportMode { COPY, REENCODE }

    private val pickVideos = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        var added = 0
        uris.forEach { uri ->
            try { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
            if (videos.none { it.uri == uri }) {
                val name = queryDisplayName(uri) ?: "Video ${videos.size + 1}"
                val duration = readDuration(uri)
                videos.add(VideoEntry(uri, name, duration))
                added++
            }
        }
        updateEmptyState()
        if (player == null && videos.isNotEmpty()) playVideo(0, 0L)
        Toast.makeText(this, "$added video(s) imported. Choose Lines Numbers or Time Lines to create storyboard pieces.", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
        adapter = StoryboardAdapter(segments, onTap = { segment -> if (segment.videoIndex >= 0) playSegment(segment) })
        grid.adapter = adapter
        restoreNormalStoryboardSlots()
        updateEmptyState()
    }

    private fun buildInterface() {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF101D36.toInt()) }

        val topScroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
        val topBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFFE8E5DC.toInt()) }
        topBar.addView(toolButton("Import\nVideos", 76, 72) { pickVideos.launch(arrayOf("video/*")) })
        topBar.addView(toolButton("Export\nVideos", 76, 72) { showExportMode() })
        topBar.addView(toolButton("Delete", 86, 72, red = true) { deleteSelectedSegments() })
        topBar.addView(toolButton("On Video\nText", 76, 72) { comingSoon("Text on video") })
        topBar.addView(toolButton("Make By\nNoise\nBlur • Sharpen", 76, 72) { comingSoon("Image effects") })
        topBar.addView(toolButton("Edit\nColor\nLight", 76, 72) { comingSoon("Color and light") })
        topBar.addView(toolButton("ReDo\nUnDo", 76, 72) { comingSoon("Undo / Redo") })
        topBar.addView(toolButton("Tracks\nVideos\nVoices\nSubtitles", 76, 72) { comingSoon("Tracks") })
        topBar.addView(toolButton("Crop\nResize\nRatio", 76, 72) { comingSoon("Crop / Resize / Ratio") })
        topBar.addView(toolButton("Merge\nJoin", 76, 72) { comingSoon("Merge / Join") })
        topScroll.addView(topBar)
        page.addView(topScroll, LinearLayout.LayoutParams(-1, dp(72)))

        val previewArea = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFF05080D.toInt()) }
        val previewFrame = FrameLayout(this).apply { setBackgroundColor(0xFF05080D.toInt()) }
        playerView = PlayerView(this).apply { useController = true; setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING); setBackgroundColor(0xFF05080D.toInt()) }
        previewFrame.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        emptyLabel = TextView(this).apply { text = "Import videos, then split them into storyboard pieces"; textSize = 14f; setTextColor(0xFFE6EAF2.toInt()); gravity = Gravity.CENTER }
        previewFrame.addView(emptyLabel, FrameLayout.LayoutParams(-1, -1))
        previewArea.addView(previewFrame, LinearLayout.LayoutParams(0, -1, 1f))

        val sideControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFE8E5DC.toInt()) }
        sideControls.addView(toolButton("Play\nPause", 82, 58) { togglePlayback() })
        sideControls.addView(toolButton("Speed", 82, 58) { showSpeedOptions() })
        sideControls.addView(toolButton("Delete\nOutside Frames", 82, 68) { keepSelectedSegments() })
        sideControls.addView(toolButton("Frame\nDelete", 82, 58) { deleteSelectedSegments() })
        previewArea.addView(sideControls, LinearLayout.LayoutParams(dp(82), -1))
        page.addView(previewArea, LinearLayout.LayoutParams(-1, 0, 1.12f))

        val storyboardBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFFE8E5DC.toInt()) }
        storyboardBar.addView(toolButton("Up\nBetween\nDown", 72, 60) { showSegmentOrderMenu() }, LinearLayout.LayoutParams(0, dp(60), 1f))
        storyboardBar.addView(toolButton("Search\nBy Photo", 72, 60) { comingSoon("Search by photo") }, LinearLayout.LayoutParams(0, dp(60), 1f))
        storyboardBar.addView(toolButton("Columns\n5", 72, 60) { showColumnsMenu() }, LinearLayout.LayoutParams(0, dp(60), 1f))
        storyboardBar.addView(toolButton("Time\nLines", 72, 60) { showTimeSplitDialog() }, LinearLayout.LayoutParams(0, dp(60), 1f))
        storyboardBar.addView(toolButton("Select\nAll", 72, 60) { adapter.selectAll() }, LinearLayout.LayoutParams(0, dp(60), 1f))
        storyboardBar.addView(toolButton("Inverse\nSelected", 72, 60) { adapter.invertSelection() }, LinearLayout.LayoutParams(0, dp(60), 1f))
        storyboardBar.addView(toolButton("Unselect\nAll", 72, 60) { adapter.clearSelection() }, LinearLayout.LayoutParams(0, dp(60), 1f))
        storyboardBar.addView(toolButton("All\nVideos", 72, 60) { showAllVideos() }, LinearLayout.LayoutParams(0, dp(60), 1f))
        storyboardBar.addView(toolButton("All\nView", 72, 60) { adapter.clearFilter(); adapter.notifyDataSetChanged() }, LinearLayout.LayoutParams(0, dp(60), 1f))
        page.addView(storyboardBar, LinearLayout.LayoutParams(-1, dp(60)))

        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, storyboardColumns)
            setBackgroundColor(0xFF101D36.toInt())
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(0, 0, 0, 0)
            clipToPadding = true
        }
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1.9f))
        setContentView(page)
    }

    private fun toolButton(label: String, width: Int, height: Int, red: Boolean = false, action: () -> Unit): Button =
        Button(this).apply {
            text = label; textSize = 10.5f; isAllCaps = false
            setTextColor(if (red) 0xFF7B1616.toInt() else 0xFF9A6427.toInt())
            setBackgroundColor(if (red) 0xFFE65B55.toInt() else 0xFFE8E5DC.toInt())
            setPadding(dp(1), 0, dp(1), 0); minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            stateListAnimator = null
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(dp(width), dp(height)).apply { setMargins(0, 0, 0, 0) }
        }


    private fun showColumnsMenu() {
        val options = (1..15).map { it.toString() }.toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("Storyboard columns")
            .setSingleChoiceItems(options, storyboardColumns - 1) { dialog, which ->
                storyboardColumns = which + 1
                (grid.layoutManager as? GridLayoutManager)?.spanCount = storyboardColumns
                // Keep the existing control in its exact position; only its label changes.
                val bar = grid.parent as? LinearLayout
                dialog.dismiss()
                toast("Storyboard columns: $storyboardColumns")
                adapter.notifyDataSetChanged()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun restoreNormalStoryboardSlots() {
        while (segments.size < normalStoryboardSlots) {
            segments.add(StorySegment(-segments.size.toLong() - 1L, -1, "", 0L, 0L))
        }
        adapter.notifyDataSetChanged()
    }

    private fun showCountSplitDialog() {
        if (videos.isEmpty()) { toast("Import videos first"); return }
        val input = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; setText("20"); hint = "Number of pieces per video" }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        android.app.AlertDialog.Builder(this).setTitle("Split by number of pieces")
            .setMessage("Each imported video will be divided into equal-duration pieces.")
            .setView(box).setPositiveButton("Create storyboard") { _, _ ->
                val count = input.text.toString().toIntOrNull()
                if (count == null || count !in 1..500) toast("Enter a number from 1 to 500") else createSegments(count, null)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showTimeSplitDialog() {
        if (videos.isEmpty()) { toast("Import videos first"); return }
        val input = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL; setText("5"); hint = "Seconds per piece" }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        android.app.AlertDialog.Builder(this).setTitle("Split by time")
            .setMessage("Create one storyboard piece for every entered number of seconds.")
            .setView(box).setPositiveButton("Create storyboard") { _, _ ->
                val seconds = input.text.toString().toDoubleOrNull()
                if (seconds == null || seconds <= 0.0 || seconds > 86400.0) toast("Enter a valid interval in seconds") else createSegments(null, (seconds * 1000).toLong())
            }.setNegativeButton("Cancel", null).show()
    }

    private fun createSegments(count: Int?, intervalMs: Long?) {
        thumbJobs.forEach { it.cancel(true) }; thumbJobs.clear()
        segments.clear()
        videos.forEachIndexed { videoIndex, video ->
            val duration = video.durationMs
            if (duration <= 0L) return@forEachIndexed
            val pieceCount = count ?: ((duration + intervalMs!! - 1) / intervalMs).toInt().coerceAtLeast(1)
            val pieceDuration = if (count != null) max(1L, duration / pieceCount) else intervalMs!!
            var start = 0L
            var part = 0
            while (start < duration && part < 500) {
                val end = if (count != null && part == pieceCount - 1) duration else minOf(duration, start + pieceDuration)
                if (end <= start) break
                segments.add(StorySegment(nextSegmentId++, videoIndex, video.name, start, end))
                start = end; part++
            }
        }
        restoreNormalStoryboardSlots()
        adapter.clearSelection(); adapter.clearFilter(); adapter.notifyDataSetChanged(); updateEmptyState()
        segments.filter { it.videoIndex >= 0 }.forEach { segment ->
            val uri = videos[segment.videoIndex].uri
            thumbJobs += thumbExecutor.submit {
                val bitmap = extractThumbnail(uri, segment.startMs)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        segment.thumbnail = bitmap
                        val index = segments.indexOfFirst { it.id == segment.id }
                        if (index >= 0) adapter.notifyItemChanged(index)
                    } else bitmap?.recycle()
                }
            }
        }
        toast("Created ${segments.size} storyboard pieces using 3 thumbnail workers")
    }

    private fun extractThumbnail(uri: Uri, timeMs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.getFrameAtTime(timeMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (_: Exception) { null } finally { try { retriever.release() } catch (_: Exception) { } }
    }

    private fun readDuration(uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try { retriever.setDataSource(this, uri); retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L }
        catch (_: Exception) { 0L } finally { try { retriever.release() } catch (_: Exception) { } }
    }

    private fun playSegment(segment: StorySegment) {
        playVideo(segment.videoIndex, segment.startMs)
    }

    private fun playVideo(index: Int, startMs: Long) {
        val video = videos.getOrNull(index) ?: return
        activeVideoIndex = index
        if (player == null) player = ExoPlayer.Builder(this).build().also { playerView.player = it }
        player?.setMediaItem(MediaItem.fromUri(video.uri))
        player?.prepare()
        player?.seekTo(startMs)
        player?.playWhenReady = true
        emptyLabel.visibility = View.GONE
    }

    private fun showSegmentOrderMenu() {
        val options = arrayOf("Move selected pieces up", "Move selected pieces down", "Split selected pieces at midpoint")
        android.app.AlertDialog.Builder(this).setItems(options) { _, which ->
            when (which) { 0 -> adapter.moveSelected(-1); 1 -> adapter.moveSelected(1); 2 -> splitSelectedAtMidpoint() }
        }.show()
    }

    private fun splitSelectedAtMidpoint() {
        val selected = adapter.selectedIds()
        if (selected.isEmpty()) { toast("Select one or more storyboard pieces first"); return }
        val targets = segments.filter { it.videoIndex >= 0 && it.id in selected }
        targets.forEach { old ->
            val middle = old.startMs + (old.endMs - old.startMs) / 2
            if (middle > old.startMs && middle < old.endMs) {
                val index = segments.indexOf(old)
                segments.removeAt(index)
                segments.add(index, StorySegment(nextSegmentId++, old.videoIndex, old.videoName, middle, old.endMs))
                segments.add(index, StorySegment(nextSegmentId++, old.videoIndex, old.videoName, old.startMs, middle))
            }
        }
        adapter.clearSelection(); adapter.notifyDataSetChanged(); toast("Selected pieces split at midpoint")
        segments.filter { it.videoIndex >= 0 && it.thumbnail == null }.forEach { segment ->
            val uri = videos[segment.videoIndex].uri
            thumbJobs += thumbExecutor.submit { val bmp = extractThumbnail(uri, segment.startMs); runOnUiThread { segment.thumbnail = bmp; val i = segments.indexOfFirst { it.id == segment.id }; if (i >= 0) adapter.notifyItemChanged(i) } }
        }
    }

    private fun deleteSelectedSegments() {
        val ids = adapter.selectedIds()
        if (ids.isEmpty()) { toast("Select storyboard pieces first"); return }
        segments.removeAll { it.id in ids && it.videoIndex >= 0 }
        restoreNormalStoryboardSlots()
        adapter.clearSelection(); adapter.notifyDataSetChanged(); updateEmptyState()
    }

    private fun keepSelectedSegments() {
        val ids = adapter.selectedIds()
        if (ids.isEmpty()) { toast("Select the pieces you want to keep first"); return }
        segments.removeAll { it.id !in ids && it.videoIndex >= 0 }
        restoreNormalStoryboardSlots()
        adapter.clearSelection(); adapter.notifyDataSetChanged(); updateEmptyState()
        toast("Unselected storyboard pieces removed")
    }

    private fun showAllVideos() {
        if (videos.isEmpty()) { toast("No imported videos"); return }
        val names = videos.map { "${it.name}  (${formatTime(it.durationMs)})" }.toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("Imported videos").setItems(names) { _, which ->
            val video = videos[which]
            val segment = segments.firstOrNull { it.videoIndex == which }
            if (segment != null) playSegment(segment) else playVideo(which, 0L)
        }.show()
    }

    private fun showExportMode() {
        val choices = arrayOf("Keep original codec (stream copy)", "Re-encode / change video structure")
        android.app.AlertDialog.Builder(this).setTitle("Export mode")
            .setSingleChoiceItems(choices, if (selectedExportMode == ExportMode.COPY) 0 else 1) { dialog, which ->
                selectedExportMode = if (which == 0) ExportMode.COPY else ExportMode.REENCODE
                dialog.dismiss()
                toast(if (which == 0) "Stream-copy mode selected" else "Re-encode mode selected")
            }.setNegativeButton("Cancel", null).show()
    }

    private fun togglePlayback() { val p = player; if (p == null) { if (videos.isNotEmpty()) showAllVideos() else toast("Import a video first") } else if (p.isPlaying) p.pause() else p.play() }
    private fun showSpeedOptions() {
        val speeds = arrayOf("0.5×", "0.75×", "1.0×", "1.25×", "1.5×", "2.0×")
        android.app.AlertDialog.Builder(this).setTitle("Playback speed").setItems(speeds) { _, which -> player?.setPlaybackSpeed(floatArrayOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)[which]) }.show()
    }
    private fun queryDisplayName(uri: Uri): String? = try { contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } } catch (_: Exception) { null }
    private fun formatTime(ms: Long): String = String.format(java.util.Locale.US, "%02d:%02d", ms / 60000, (ms / 1000) % 60)
    private fun updateEmptyState() { emptyLabel.visibility = if (videos.isEmpty()) View.VISIBLE else View.GONE }
    private fun comingSoon(feature: String) { toast("$feature will be implemented in its editing stage") }
    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onStop() { super.onStop(); player?.pause() }
    override fun onDestroy() {
        thumbJobs.forEach { it.cancel(true) }; thumbExecutor.shutdownNow()
        playerView.player = null; player?.release(); player = null
        super.onDestroy()
    }
}

private class StoryboardAdapter(
    private val items: MutableList<StorySegment>,
    private val onTap: (StorySegment) -> Unit
) : RecyclerView.Adapter<StoryboardAdapter.SegmentHolder>() {
    private val selected = linkedSetOf<Long>()
    private var filteredVideoIndex: Int? = null
    class SegmentHolder(val frame: FrameLayout) : RecyclerView.ViewHolder(frame)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SegmentHolder {
        val frame = FrameLayout(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.density * 92).toInt())
            setBackgroundColor(0xFF1A2D4B.toInt())
        }
        return SegmentHolder(frame)
    }
    override fun onBindViewHolder(holder: SegmentHolder, position: Int) {
        val segment = visibleItems().getOrNull(position) ?: return
        val ctx = holder.frame.context
        holder.frame.removeAllViews()
        holder.frame.setBackgroundColor(if (segment.id in selected) 0xFF526C8D.toInt() else 0xFF1A2D4B.toInt())
        if (segment.videoIndex >= 0) {
            val image = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF20395F.toInt()); setImageBitmap(segment.thumbnail) }
            holder.frame.addView(image, FrameLayout.LayoutParams(-1, -1))
        }
        if (segment.videoIndex >= 0 && segment.thumbnail == null) {
            val loading = TextView(ctx).apply { text = "…"; textSize = 26f; gravity = Gravity.CENTER; setTextColor(0xFFB9C9E0.toInt()) }
            holder.frame.addView(loading, FrameLayout.LayoutParams(-1, -1))
        }
        val number = TextView(ctx).apply { text = "${position + 1}"; textSize = 10f; setTextColor(-1); setPadding(3, 0, 3, 1); setBackgroundColor(0x99000000.toInt()) }
        holder.frame.addView(number, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
        val time = TextView(ctx).apply { text = if (segment.videoIndex >= 0) "${format(segment.startMs)}–${format(segment.endMs)}" else ""; textSize = 8f; setTextColor(-1); setPadding(2, 0, 2, 0); setBackgroundColor(0x99000000.toInt()) }
        holder.frame.addView(time, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        if (segment.id in selected) {
            val mark = TextView(ctx).apply { text = "✓"; textSize = 14f; setTextColor(-1); setPadding(4, 0, 4, 0); setBackgroundColor(0xCC16834A.toInt()) }
            holder.frame.addView(mark, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        }
        holder.frame.setOnClickListener { if (segment.videoIndex >= 0) onTap(segment) }
        holder.frame.setOnLongClickListener { if (segment.videoIndex >= 0) { if (!selected.add(segment.id)) selected.remove(segment.id); notifyItemChanged(position) }; true }
    }
    override fun getItemCount(): Int = visibleItems().size
    fun selectedIds(): Set<Long> = selected.filter { id -> items.any { it.id == id && it.videoIndex >= 0 } }.toSet()
    fun selectAll() { selected.clear(); visibleItems().filter { it.videoIndex >= 0 }.forEach { selected.add(it.id) }; notifyDataSetChanged() }
    fun clearSelection() { selected.clear(); notifyDataSetChanged() }
    fun invertSelection() { visibleItems().filter { it.videoIndex >= 0 }.forEach { if (!selected.add(it.id)) selected.remove(it.id) }; notifyDataSetChanged() }
    fun clearFilter() { filteredVideoIndex = null }
    fun moveSelected(direction: Int) {
        if (selected.isEmpty()) return
        val indices = items.indices.filter { items[it].id in selected }
        if (direction < 0) indices.forEach { i -> if (i > 0 && items[i - 1].id !in selected) java.util.Collections.swap(items, i, i - 1) }
        else indices.reversed().forEach { i -> if (i < items.lastIndex && items[i + 1].id !in selected) java.util.Collections.swap(items, i, i + 1) }
        notifyDataSetChanged()
    }
    private fun visibleItems(): List<StorySegment> = if (filteredVideoIndex == null) items else items.filter { it.videoIndex == filteredVideoIndex }
    private fun format(ms: Long): String = String.format(java.util.Locale.US, "%02d:%02d", ms / 60000, (ms / 1000) % 60)
}
