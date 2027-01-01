package com.revideos.app

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.AudioManager
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import kotlin.math.max
import org.mp4parser.Box
import org.mp4parser.Container
import org.mp4parser.IsoFile
import org.mp4parser.boxes.apple.AppleCommentBox
import org.mp4parser.boxes.apple.AppleItemListBox
import org.mp4parser.boxes.iso14496.part12.ChunkOffsetBox
import org.mp4parser.boxes.iso14496.part12.FreeBox
import org.mp4parser.boxes.iso14496.part12.HandlerBox
import org.mp4parser.boxes.iso14496.part12.MetaBox
import org.mp4parser.boxes.iso14496.part12.MovieBox
import org.mp4parser.boxes.iso14496.part12.UserDataBox
import org.mp4parser.boxes.iso14496.part12.XmlBox
import org.mp4parser.tools.Path
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.Channels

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
    // Five thumbnail workers; queued work is reprioritized as the viewport moves.
    private val thumbExecutor = ThreadPoolExecutor(
        5, 5, 0L, TimeUnit.MILLISECONDS, PriorityBlockingQueue<Runnable>()
    )
    private val metadataExecutor = Executors.newSingleThreadExecutor()
    private val thumbTasks = ConcurrentHashMap<Long, ThumbnailTask>()
    private var nextSegmentId = 1L
    private var activeVideoIndex = -1
    private var selectedExportMode = ExportMode.COPY
    private val exportExecutor = Executors.newSingleThreadExecutor()
    private var pendingExportSegments: List<StorySegment> = emptyList()
    private var storyboardColumns = 5
    private var gestureStartY = 0f
    private var gestureStartValue = 0f
    private var gestureSide = 0
    private var gestureChanged = false
    private var playerBrightness = 1f
    private var playerVolume = 1f
    private var slidePlaybackArmed = false
    private var autoTagEnabled = false
    private var repeatPointA: Long? = null
    private var repeatPointB: Long? = null
    private var repeatABEnabled = false
    private val repeatHandler = Handler(Looper.getMainLooper())
    private val repeatTicker = object : Runnable {
        override fun run() {
            val p = player
            val a = repeatPointA
            val b = repeatPointB
            if (repeatABEnabled && p != null && p.isPlaying && a != null && b != null && b > a) {
                if (p.currentPosition >= b) p.seekTo(a)
            }
            if (repeatABEnabled) repeatHandler.postDelayed(this, 80L)
        }
    }
    private var pendingCoverBitmap: Bitmap? = null
    private val undoHistory = ArrayDeque<List<StorySegment>>()
    private val redoHistory = ArrayDeque<List<StorySegment>>()
    private var autoTagCustomText = ""
    private var autoTagAutomaticText = ""
    private var pendingAutoTagValue: String? = null
    private val normalStoryboardSlots = 120

    private enum class ExportMode { COPY, REENCODE }

    private val createExportFile = registerForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        if (uri != null) startStreamCopyExport(uri)
    }
    private val createCoverFile = registerForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        val bitmap = pendingCoverBitmap
        pendingCoverBitmap = null
        if (uri != null && bitmap != null) {
            metadataExecutor.execute {
                val saved = try {
                    contentResolver.openOutputStream(uri)?.use { output ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)
                    } ?: false
                } catch (_: Exception) { false }
                runOnUiThread {
                    if (saved) toast("Cover frame saved") else toast("Could not save cover frame")
                    bitmap.recycle()
                }
            }
        } else bitmap?.recycle()
    }

    private val pickVideos = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        val known = videos.map { it.uri }.toMutableSet()
        val newUris = uris.filter { known.add(it) }
        newUris.forEach { uri ->
            try { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
        }
        if (newUris.isEmpty()) { toast("These videos are already imported"); return@registerForActivityResult }
        val firstIndex = videos.size
        metadataExecutor.execute {
            val entries = newUris.mapIndexed { offset, uri ->
                val name = queryDisplayName(uri) ?: "Video ${firstIndex + offset + 1}"
                VideoEntry(uri, name, readDuration(uri))
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                videos.addAll(entries)
                updateEmptyState()
                if (player == null && videos.isNotEmpty()) playVideo(0, 0L)
                createInitialStoryboard()
                toast("${entries.size} video(s) imported; storyboard is rendering in the background.")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
        adapter = StoryboardAdapter(segments) { segment -> if (slidePlaybackArmed) playSegment(segment) }
        grid.adapter = adapter
        restoreNormalStoryboardSlots()
        updateEmptyState()
        handleIncomingVideoIntent(intent)
    }

    private fun handleIncomingVideoIntent(incoming: android.content.Intent?) {
        if (incoming == null) return
        val incomingUris = mutableListOf<Uri>()
        when (incoming.action) {
            android.content.Intent.ACTION_SEND -> (incoming.getParcelableExtra<Uri>(android.content.Intent.EXTRA_STREAM))?.let { incomingUris.add(it) }
            android.content.Intent.ACTION_VIEW -> incoming.data?.let { incomingUris.add(it) }
            android.content.Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val list = incoming.getParcelableArrayListExtra<Uri>(android.content.Intent.EXTRA_STREAM)
                list?.let { incomingUris.addAll(it) }
            }
        }
        val known = videos.map { it.uri }.toMutableSet()
        val newUris = incomingUris.filter { known.add(it) }
        newUris.forEach { uri ->
            try { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
        }
        if (newUris.isNotEmpty()) {
            val firstIndex = videos.size
            metadataExecutor.execute {
            val entries = newUris.mapIndexed { offset, uri ->
                VideoEntry(uri, queryDisplayName(uri) ?: "Video ${firstIndex + offset + 1}", readDuration(uri))
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                videos.addAll(entries)
                updateEmptyState()
                if (player == null) playVideo(videos.lastIndex, 0L)
                createInitialStoryboard()
            }
            }
        }
    }

    private fun selectedSourceVideo(): VideoEntry? {
        val selected = adapter.selectedIds()
        val index = segments.firstOrNull { it.id in selected && it.videoIndex >= 0 }?.videoIndex
            ?: activeVideoIndex.takeIf { it >= 0 }
        return videos.getOrNull(index ?: -1)
    }

    private fun createInitialStoryboard() {
        if (videos.isEmpty()) return
        undoHistory.clear(); redoHistory.clear()
        cancelThumbnailTasks()
        segments.clear()
        val valid = videos.indices.filter { videos[it].durationMs > 0L }
        if (valid.isEmpty()) { restoreNormalStoryboardSlots(); adapter.notifyDataSetChanged(); return }
        val totalSlots = normalStoryboardSlots
        val base = totalSlots / valid.size
        var remainder = totalSlots % valid.size
        valid.forEach { videoIndex ->
            val count = base + if (remainder-- > 0) 1 else 0
            val video = videos[videoIndex]
            val pieceDuration = max(1L, video.durationMs / count.coerceAtLeast(1))
            repeat(count.coerceAtLeast(1)) { part ->
                val start = part * pieceDuration
                if (start < video.durationMs) {
                    val end = if (part == count - 1) video.durationMs else minOf(video.durationMs, start + pieceDuration)
                    segments.add(StorySegment(nextSegmentId++, videoIndex, video.name, start, end))
                }
            }
        }
        restoreNormalStoryboardSlots()
        adapter.clearSelection(); adapter.clearFilter(); adapter.notifyDataSetChanged()
        grid.post { scheduleMissingThumbnails() }
    }

    private fun buildInterface() {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF101D36.toInt()) }

        val topScroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
        val topBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFFE8E5DC.toInt()) }
        topBar.addView(toolButton("Import\nVideos", 76, 72) { pickVideos.launch(arrayOf("video/*")) })
        topBar.addView(toolButton("Save /\nExport", 76, 72) { showExportMode() })
        topBar.addView(toolButton("Delete", 86, 72, red = true) { deleteSelectedSegments() })
        topBar.addView(toolButton("On Video\nText", 76, 72) { comingSoon("Text on video") })
        topBar.addView(toolButton("Make By\nNoise\nBlur • Sharpen", 76, 72) { comingSoon("Image effects") })
        topBar.addView(toolButton("Edit\nColor\nLight", 76, 72) { comingSoon("Color and light") })
        topBar.addView(toolButton("ReDo\nUnDo", 76, 72) { showUndoRedoMenu() })
        topBar.addView(toolButton("Tracks\nVideos\nVoices\nSubtitles", 76, 72) { comingSoon("Tracks") })
        topBar.addView(toolButton("Crop\nResize\nRatio", 76, 72) { comingSoon("Crop / Resize / Ratio") })
        topBar.addView(toolButton("Merge\nJoin", 76, 72) { comingSoon("Merge / Join") })
        topScroll.addView(topBar)
        page.addView(topScroll, LinearLayout.LayoutParams(-1, dp(72)))

        val previewArea = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFF05080D.toInt()) }
        val leftControls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFFE8E5DC.toInt()) }
        val leftColA = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val leftColB = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        leftColA.addView(toolButton("REST", 58, 54) { player?.seekTo(0) })
        leftColA.addView(toolButton("Repeat\nA To B", 58, 54) { showRepeatABDialog() })
        leftColA.addView(toolButton("Next\nVideo", 58, 54) { if (videos.isNotEmpty()) playVideo(((activeVideoIndex + 1).coerceAtLeast(0)) % videos.size, 0L) })
        leftColA.addView(toolButton("Cover\nFrame", 58, 54) { captureCoverFrame() })
        leftColB.addView(toolButton("Forward\nPlay", 58, 54) { player?.seekTo((player?.currentPosition ?: 0L) + 5000L) })
        leftColB.addView(toolButton("Back\nPlay", 58, 54) { player?.seekTo(((player?.currentPosition ?: 0L) - 5000L).coerceAtLeast(0L)) })
        leftColB.addView(toolButton("Next\nSlide", 58, 54) { adapter.moveSelectionCursor(1) })
        leftColB.addView(toolButton("Video Info", 58, 54) { showVideoInfo() })
        leftControls.addView(leftColA); leftControls.addView(leftColB)
        previewArea.addView(leftControls, LinearLayout.LayoutParams(dp(116), -1))

        val playerColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF05080D.toInt())
        }
        val previewFrame = FrameLayout(this).apply { setBackgroundColor(0xFF05080D.toInt()) }
        playerView = PlayerView(this).apply {
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setBackgroundColor(0xFF05080D.toInt())
        }
        previewFrame.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        emptyLabel = TextView(this).apply {
            text = "Import videos, then split them into storyboard pieces"
            textSize = 14f
            setTextColor(0xFFE6EAF2.toInt())
            gravity = Gravity.CENTER
        }
        previewFrame.addView(emptyLabel, FrameLayout.LayoutParams(-1, -1))
        // This overlay changes only the displayed video brightness; it never
        // changes the Android device/window screen brightness.
        val playerBrightnessOverlay = View(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            alpha = 0f
            isClickable = false
        }
        previewFrame.addView(playerBrightnessOverlay, FrameLayout.LayoutParams(-1, -1))
        val gestureOverlay = View(this).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            isClickable = true
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        gestureStartY = event.y
                        gestureSide = if (event.x < view.width / 2f) 0 else 1
                        gestureChanged = false
                        gestureStartValue = if (gestureSide == 0) playerBrightness else playerVolume
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val delta = gestureStartY - event.y
                        if (kotlin.math.abs(delta) > dp(8)) gestureChanged = true
                        if (gestureChanged) {
                            val fraction = (delta / view.height.coerceAtLeast(1).toFloat()) * 1.8f
                            if (gestureSide == 0) {
                                playerBrightness = (gestureStartValue + fraction).coerceIn(0.08f, 1f)
                                playerBrightnessOverlay.alpha = 1f - playerBrightness
                            } else {
                                playerVolume = (gestureStartValue + fraction).coerceIn(0f, 1f)
                                player?.volume = playerVolume
                            }
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (!gestureChanged) togglePlayback()
                        view.performClick()
                        true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> true
                    else -> true
                }
            }
        }
        previewFrame.addView(gestureOverlay, FrameLayout.LayoutParams(-1, -1))
        playerColumn.addView(previewFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        val playerTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFFE8E5DC.toInt())
            addView(toolButton("Back 5s", 56, 32) { player?.seekTo(((player?.currentPosition ?: 0L) - 5000L).coerceAtLeast(0L)) })
            addView(toolButton("Play / Pause", 76, 32) { armSlidePlaybackAndToggle() })
            addView(toolButton("Forward 5s", 66, 32) { player?.seekTo((player?.currentPosition ?: 0L) + 5000L) })
            addView(toolButton("Speed", 54, 32) { showSpeedOptions() })
        }
        playerColumn.addView(playerTools, LinearLayout.LayoutParams(-1, dp(34)))
        previewArea.addView(playerColumn, LinearLayout.LayoutParams(0, -1, 1f))

        val sideControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFE8E5DC.toInt()) }
        sideControls.addView(toolButton("Play\nPause", 76, 58) { armSlidePlaybackAndToggle() })
        sideControls.addView(toolButton("Speed", 76, 58) { showSpeedOptions() })
        sideControls.addView(toolButton("Delete\nOutside Frames", 76, 68) { keepSelectedSegments() })
        sideControls.addView(toolButton("Frame\nDelete", 76, 58) { deleteSelectedSegments() })
        previewArea.addView(sideControls, LinearLayout.LayoutParams(dp(76), -1))
        page.addView(previewArea, LinearLayout.LayoutParams(-1, 0, 1.12f))

        // Keep every storyboard command reachable on narrow screens. The previous
        // weighted row squeezed eleven controls into the viewport and clipped labels.
        val storyboardScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = true
            setBackgroundColor(0xFFE8E5DC.toInt())
            clipToPadding = false
        }
        val storyboardBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFFE8E5DC.toInt())
        }
        fun addStoryboardTool(label: String, action: () -> Unit) {
            storyboardBar.addView(toolButton(label, 78, 60, action = action), LinearLayout.LayoutParams(dp(78), dp(60)))
        }
        addStoryboardTool("Up\nBetween\nDown") { showSegmentOrderMenu() }
        addStoryboardTool("Search\nBy Photo") { comingSoon("Search by photo") }
        addStoryboardTool("Columns\n5") { showColumnsMenu() }
        addStoryboardTool("Time\nLines") { showTimeSplitDialog() }
        addStoryboardTool("Select\nAll") {
            adapter.selectAll()
            toast("Selected ${adapter.selectedIds().size} slides")
        }
        addStoryboardTool("Unselect\nAll") {
            adapter.clearSelection()
            toast("Selection cleared")
        }
        addStoryboardTool("Inverse\nSelect") {
            adapter.invertSelection()
            toast("Selected ${adapter.selectedIds().size} slides")
        }
        addStoryboardTool("All\nVideos") { showAllVideos() }
        val autoTagButton = toolButton("Auto tag", 78, 60) {
            showAutoTagSettings()
        }
        storyboardBar.addView(autoTagButton, LinearLayout.LayoutParams(dp(78), dp(60)))
        addStoryboardTool("All\nView") { adapter.clearFilter(); adapter.notifyDataSetChanged() }
        storyboardScroll.addView(storyboardBar, ViewGroup.LayoutParams(-2, -1))
        page.addView(storyboardScroll, LinearLayout.LayoutParams(-1, dp(60)))

        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, storyboardColumns)
            setBackgroundColor(0xFF101D36.toInt())
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            // A dedicated overlay scrollbar is used below so the yellow handle
            // remains visible and draggable instead of fading like the system bar.
            isVerticalScrollBarEnabled = false
            setPadding(0, 0, 0, 0)
            clipToPadding = true
        }
        val storyboardViewport = FrameLayout(this).apply {
            setBackgroundColor(0xFF101D36.toInt())
            clipChildren = true
            clipToPadding = true
        }
        storyboardViewport.addView(grid, FrameLayout.LayoutParams(-1, -1))
        val storyboardScrollbar = StoryboardScrollbar(this, grid).apply {
            elevation = dp(8).toFloat()
        }
        storyboardViewport.addView(
            storyboardScrollbar,
            FrameLayout.LayoutParams(dp(18), -1, Gravity.END or Gravity.TOP)
        )
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                storyboardScrollbar.invalidate()
                updateThumbnailPriorities()
            }
        })
        storyboardViewport.post { storyboardScrollbar.invalidate() }
        page.addView(storyboardViewport, LinearLayout.LayoutParams(-1, 0, 1.9f))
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


    private fun clearRepeatABState() {
        repeatABEnabled = false
        repeatHandler.removeCallbacks(repeatTicker)
        repeatPointA = null
        repeatPointB = null
    }

    private fun showRepeatABDialog() {
        if (player == null || videos.isEmpty()) { toast("Import and play a video first"); return }
        val current = player?.currentPosition ?: 0L
        val status = "A: ${repeatPointA?.let { formatTime(it) } ?: "not set"}    B: ${repeatPointB?.let { formatTime(it) } ?: "not set"}"
        val items = arrayOf(
            "Set point A to current position (${formatTime(current)})",
            "Set point B to current position (${formatTime(current)})",
            if (repeatABEnabled) "Disable A–B repeat" else "Enable A–B repeat",
            "Clear A and B"
        )
        android.app.AlertDialog.Builder(this).setTitle("Repeat A to B")
            .setMessage(status)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> { repeatPointA = current; toast("Point A set to ${formatTime(current)}") }
                    1 -> { repeatPointB = current; toast("Point B set to ${formatTime(current)}") }
                    2 -> {
                        val a = repeatPointA; val b = repeatPointB
                        if (a == null || b == null || b <= a) toast("Set A and then set B after A")
                        else {
                            repeatABEnabled = !repeatABEnabled
                            repeatHandler.removeCallbacks(repeatTicker)
                            if (repeatABEnabled) repeatHandler.post(repeatTicker)
                            toast(if (repeatABEnabled) "A–B repeat enabled" else "A–B repeat disabled")
                        }
                    }
                    3 -> {
                        repeatABEnabled = false
                        repeatHandler.removeCallbacks(repeatTicker)
                        repeatPointA = null; repeatPointB = null
                        toast("A–B points cleared")
                    }
                }
            }.setNegativeButton("Close", null).show()
    }

    private fun captureCoverFrame() {
        val index = activeVideoIndex
        val video = videos.getOrNull(index)
        val position = player?.currentPosition
        if (video == null || position == null) { toast("Play a video first"); return }
        metadataExecutor.execute {
            val retriever = MediaMetadataRetriever()
            val bitmap = try {
                retriever.setDataSource(this, video.uri)
                retriever.getFrameAtTime(position * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (_: Exception) { null } finally { try { retriever.release() } catch (_: Exception) { } }
            runOnUiThread {
                if (bitmap == null) toast("Could not capture this frame")
                else {
                    pendingCoverBitmap = bitmap
                    val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
                    createCoverFile.launch("ReVideos_Cover_$stamp.jpg")
                }
            }
        }
    }

    private fun recordUndoState() {
        undoHistory.addLast(segments.map { it.copy() })
        while (undoHistory.size > 50) undoHistory.removeFirst()
        redoHistory.clear()
    }

    private fun restoreStoryboardState(state: List<StorySegment>) {
        cancelThumbnailTasks()
        segments.clear()
        segments.addAll(state.map { it.copy() })
        adapter.clearSelection()
        adapter.clearFilter()
        adapter.notifyDataSetChanged()
        updateEmptyState()
        grid.post { scheduleMissingThumbnails() }
    }

    private fun undoStoryboardEdit() {
        if (undoHistory.isEmpty()) { toast("Nothing to undo"); return }
        redoHistory.addLast(segments.map { it.copy() })
        restoreStoryboardState(undoHistory.removeLast())
        toast("Undo completed")
    }

    private fun redoStoryboardEdit() {
        if (redoHistory.isEmpty()) { toast("Nothing to redo"); return }
        undoHistory.addLast(segments.map { it.copy() })
        restoreStoryboardState(redoHistory.removeLast())
        toast("Redo completed")
    }

    private fun showUndoRedoMenu() {
        android.app.AlertDialog.Builder(this).setTitle("Undo / Redo")
            .setItems(arrayOf("Undo last storyboard change", "Redo last storyboard change")) { _, which ->
                if (which == 0) undoStoryboardEdit() else redoStoryboardEdit()
            }.show()
    }

    private fun showColumnsMenu() {
        val options = (1..15).map { it.toString() }.toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("Storyboard columns")
            .setSingleChoiceItems(options, storyboardColumns - 1) { dialog, which ->
                storyboardColumns = which + 1
                (grid.layoutManager as? GridLayoutManager)?.spanCount = storyboardColumns
                dialog.dismiss()
                grid.requestLayout()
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
        recordUndoState()
        cancelThumbnailTasks()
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
        grid.post { scheduleMissingThumbnails() }

        toast("Created ${segments.size} storyboard pieces; thumbnails are loading in the background")
    }

    private fun cancelThumbnailTasks() {
        thumbTasks.values.forEach { task ->
            thumbExecutor.queue.remove(task)
            task.cancel(true)
        }
        thumbTasks.clear()
    }

    private fun scheduleMissingThumbnails() {
        if (isFinishing || isDestroyed || !::adapter.isInitialized) return
        val validIds = segments.filter { it.videoIndex >= 0 }.map { it.id }.toSet()
        thumbTasks.entries.toList().forEach { (id, task) ->
            if (id !in validIds) {
                thumbExecutor.queue.remove(task)
                task.cancel(true)
                thumbTasks.remove(id)
            }
        }
        segments.filter { it.videoIndex >= 0 && it.thumbnail == null }.forEach { segment ->
            if (!thumbTasks.containsKey(segment.id)) {
                val task = ThumbnailTask(segment)
                task.priority = thumbnailPriority(segment)
                thumbTasks[segment.id] = task
                thumbExecutor.execute(task)
            }
        }
        updateThumbnailPriorities()
    }

    private fun updateThumbnailPriorities() {
        if (!::grid.isInitialized || !::adapter.isInitialized) return
        thumbTasks.values.forEach { task ->
            task.priority = thumbnailPriority(task.segment)
            // Reinsert queued tasks so the priority queue applies the new viewport order.
            if (thumbExecutor.queue.remove(task)) thumbExecutor.execute(task)
        }
    }

    private fun thumbnailPriority(segment: StorySegment): Int {
        val manager = grid.layoutManager as? GridLayoutManager
        val first = manager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val last = manager?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val position = adapter.visiblePositionOf(segment.id)
        return when {
            position < 0 || first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION ->
                100000 + segments.indexOfFirst { it.id == segment.id }.coerceAtLeast(0)
            position in first..last -> 0
            position < first -> first - position
            else -> position - last
        }
    }

    private inner class ThumbnailTask(val segment: StorySegment) : Runnable, Comparable<ThumbnailTask> {
        @Volatile var priority: Int = 100000
        @Volatile private var cancelled = false
        @Volatile private var runningThread: Thread? = null

        fun cancel(interrupt: Boolean) {
            cancelled = true
            if (interrupt) runningThread?.interrupt()
        }

        override fun compareTo(other: ThumbnailTask): Int {
            val byPriority = priority.compareTo(other.priority)
            return if (byPriority != 0) byPriority else segment.id.compareTo(other.segment.id)
        }

        override fun run() {
            if (cancelled) return
            runningThread = Thread.currentThread()
            try {
                if (cancelled || Thread.currentThread().isInterrupted) return
                val uri = videos.getOrNull(segment.videoIndex)?.uri ?: return
                val bitmap = extractThumbnail(uri, segment.startMs)
                if (cancelled || Thread.currentThread().isInterrupted) {
                    bitmap?.recycle()
                    return
                }
                runOnUiThread {
                    val stillCurrent = thumbTasks[segment.id] === this
                    if (stillCurrent && !cancelled && !isFinishing && !isDestroyed &&
                        segments.any { it.id == segment.id }) {
                        segment.thumbnail = bitmap
                        val index = segments.indexOfFirst { it.id == segment.id }
                        if (index >= 0) adapter.notifyItemChanged(index)
                    } else bitmap?.recycle()
                    thumbTasks.remove(segment.id, this)
                }
            } finally {
                runningThread = null
                if (cancelled) thumbTasks.remove(segment.id, this)
            }
        }
    }

    private fun extractThumbnail(uri: Uri, timeMs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            val timeUs = timeMs.coerceAtLeast(0L) * 1000L
            val frame = if (android.os.Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    320,
                    200
                )
            } else {
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            if (frame != null && (frame.width > 360 || frame.height > 240)) {
                val ratio = minOf(360f / frame.width, 240f / frame.height, 1f)
                val scaled = Bitmap.createScaledBitmap(
                    frame,
                    (frame.width * ratio).toInt().coerceAtLeast(1),
                    (frame.height * ratio).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== frame) frame.recycle()
                scaled
            } else frame
        } catch (_: Exception) { null } finally { try { retriever.release() } catch (_: Exception) { } }
    }

    private fun readDuration(uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try { retriever.setDataSource(this, uri); retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L }
        catch (_: Exception) { 0L } finally { try { retriever.release() } catch (_: Exception) { } }
    }

    private fun playSegment(segment: StorySegment) {
        if (!slidePlaybackArmed || segment.videoIndex < 0) return
        val video = videos.getOrNull(segment.videoIndex) ?: return
        val previousVideoIndex = activeVideoIndex
        if (previousVideoIndex != segment.videoIndex) clearRepeatABState()
        val p = player ?: ExoPlayer.Builder(this).build().also {
            player = it
            playerView.player = it
        }
        if (p.currentMediaItem != null && previousVideoIndex == segment.videoIndex && p.playbackState != Player.STATE_IDLE) {
            p.seekTo(segment.startMs.coerceAtLeast(0L))
            p.play()
        } else {
            p.setMediaItem(MediaItem.fromUri(video.uri), segment.startMs.coerceAtLeast(0L))
            p.prepare()
            p.play()
        }
        activeVideoIndex = segment.videoIndex
        emptyLabel.visibility = View.GONE
    }

    private fun playVideo(index: Int, startMs: Long) {
        val video = videos.getOrNull(index) ?: return
        if (activeVideoIndex != index) clearRepeatABState()
        activeVideoIndex = index
        val p = player ?: ExoPlayer.Builder(this).build().also {
            player = it
            playerView.player = it
        }
        p.setMediaItem(MediaItem.fromUri(video.uri), startMs.coerceAtLeast(0L))
        p.prepare()
        p.playWhenReady = true
        emptyLabel.visibility = View.GONE
    }

    private fun showSegmentOrderMenu() {
        val options = arrayOf("Move selected pieces up", "Move selected pieces down", "Split selected pieces at midpoint")
        android.app.AlertDialog.Builder(this).setItems(options) { _, which ->
            when (which) {
                0 -> { recordUndoState(); adapter.moveSelected(-1); toast("Moved selected pieces up") }
                1 -> { recordUndoState(); adapter.moveSelected(1); toast("Moved selected pieces down") }
                2 -> splitSelectedAtMidpoint()
            }
        }.show()
    }

    private fun splitSelectedAtMidpoint() {
        val selected = adapter.selectedIds()
        if (selected.isEmpty()) { toast("Select one or more storyboard pieces first"); return }
        val targets = segments.filter { it.videoIndex >= 0 && it.id in selected }
        if (targets.isEmpty()) return
        recordUndoState()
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
        grid.post { scheduleMissingThumbnails() }
    }

    private fun deleteSelectedSegments() {
        val ids = adapter.selectedIds()
        if (ids.isEmpty()) { toast("Select storyboard pieces first"); return }
        recordUndoState()
        segments.removeAll { it.id in ids && it.videoIndex >= 0 }
        restoreNormalStoryboardSlots()
        adapter.clearSelection(); adapter.notifyDataSetChanged(); updateEmptyState()
    }

    private fun keepSelectedSegments() {
        val ids = adapter.selectedIds()
        if (ids.isEmpty()) { toast("Select the pieces you want to keep first"); return }
        recordUndoState()
        segments.removeAll { it.id !in ids && it.videoIndex >= 0 }
        restoreNormalStoryboardSlots()
        adapter.clearSelection(); adapter.notifyDataSetChanged(); updateEmptyState()
        toast("Unselected storyboard pieces removed")
    }

    private fun showVideoInfo() {
        if (videos.isEmpty()) { toast("Import a video first"); return }
        val snapshot = videos.toList()
        val loading = android.app.AlertDialog.Builder(this)
            .setTitle("Video Info")
            .setMessage("Reading video information…")
            .setNegativeButton("Close", null)
            .create()
        loading.show()
        metadataExecutor.execute {
            val records = snapshot.mapIndexed { index, video ->
                val metadata = readVideoMetadata(video.uri)
                val date = metadata["date"].orEmpty().ifBlank { readFileModifiedDate(video.uri) }
                val size = readFileSize(video.uri)
                Triple(video, metadata + mapOf("resolvedDate" to date, "resolvedSize" to size), index)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || !loading.isShowing) return@runOnUiThread
                loading.dismiss()
                val content = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                records.forEach { (video, metadata, index) ->
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), dp(9), dp(10), dp(9))
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(0xFFF3F1EB.toInt())
                            setStroke(dp(1), 0xFF9A784E.toInt())
                            cornerRadius = dp(5).toFloat()
                        }
                    }
                    card.addView(TextView(this).apply {
                        text = "${index + 1}. ${video.name}"
                        textSize = 15f
                        setTextColor(0xFF70451E.toInt())
                        setPadding(0, 0, 0, dp(5))
                    })
                    fun addInfo(label: String, value: String) {
                        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(2), 0, dp(2)) }
                        row.addView(TextView(this).apply { text = "$label :"; textSize = 12f; setTextColor(0xFF80511F.toInt()) })
                        row.addView(TextView(this).apply {
                            text = value.ifBlank { "Not available" }
                            textSize = 13f
                            setTextColor(0xFF20252C.toInt())
                            setTextIsSelectable(true)
                        })
                        card.addView(row)
                    }
                    addInfo("Name", video.name)
                    addInfo("Date", metadata["resolvedDate"].orEmpty())
                    addInfo("Creators", metadata["creators"].orEmpty())
                    addInfo("Tag", metadata["tags"].orEmpty())
                    addInfo("Part", "${segments.count { it.videoIndex == index && it.videoIndex >= 0 }} storyboard pieces")
                    addInfo("Duration", formatTime(video.durationMs))
                    addInfo("Resolution", metadata["resolution"].orEmpty())
                    addInfo("Frame rate", metadata["frameRate"].orEmpty())
                    addInfo("Bitrate", metadata["bitrate"].orEmpty())
                    addInfo("Format", metadata["format"].orEmpty())
                    addInfo("File size", metadata["resolvedSize"].orEmpty())
                    addInfo("Rotation", metadata["rotation"].orEmpty())
                    addInfo("Location", metadata["location"].orEmpty())
                    content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(9) })
                }
                val scroll = android.widget.ScrollView(this).apply { isFillViewport = true; addView(content) }
                android.app.AlertDialog.Builder(this)
                    .setTitle("Video Info — All Videos (${snapshot.size})")
                    .setView(scroll)
                    .setPositiveButton("Close", null)
                    .show()
            }
        }
    }

    private fun readVideoMetadata(uri: Uri): Map<String, String> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            fun value(key: Int): String = retriever.extractMetadata(key)?.trim().orEmpty()
            val width = value(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = value(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val creators = listOf(
                value(MediaMetadataRetriever.METADATA_KEY_AUTHOR),
                value(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                value(MediaMetadataRetriever.METADATA_KEY_WRITER),
                value(MediaMetadataRetriever.METADATA_KEY_COMPOSER)
            ).filter { it.isNotBlank() }.distinct().joinToString(", ")
            val tags = listOf(
                value(MediaMetadataRetriever.METADATA_KEY_GENRE),
                value(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                value(MediaMetadataRetriever.METADATA_KEY_TITLE)
            ).filter { it.isNotBlank() }.distinct().joinToString(" • ")
            mapOf(
                "date" to value(MediaMetadataRetriever.METADATA_KEY_DATE),
                "creators" to creators,
                "tags" to tags,
                "resolution" to if (width.isNotBlank() && height.isNotBlank()) "${width} × ${height}" else "",
                "frameRate" to value(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE).let { if (it.isBlank()) "" else "$it fps" },
                "bitrate" to value(MediaMetadataRetriever.METADATA_KEY_BITRATE).let { if (it.isBlank()) "" else "${it.toLongOrNull()?.div(1000) ?: it} kbps" },
                "format" to value(MediaMetadataRetriever.METADATA_KEY_MIMETYPE),
                "rotation" to value(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).let { if (it.isBlank()) "" else "$it°" },
                "location" to value(MediaMetadataRetriever.METADATA_KEY_LOCATION)
            )
        } catch (_: Exception) {
            emptyMap()
        } finally { try { retriever.release() } catch (_: Exception) { } }
    }

    private fun readFileSize(uri: Uri): String {
        return try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    val bytes = cursor.getLong(0)
                    when {
                        bytes >= 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
                        bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
                        bytes >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
                        else -> "$bytes bytes"
                    }
                } else ""
            } ?: ""
        } catch (_: Exception) { "" }
    }

    private fun readFileModifiedDate(uri: Uri): String {
        return try {
            contentResolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DATE_MODIFIED), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    val seconds = cursor.getLong(0)
                    if (seconds > 0L) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(seconds * 1000L)) else ""
                } else ""
            } ?: ""
        } catch (_: Exception) { "" }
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
        val selected = adapter.selectedIds()
        if (selected.isEmpty()) { toast("Tap storyboard slides to select them first"); return }
        val chosen = segments.filter { it.id in selected && it.videoIndex >= 0 }
        if (chosen.isEmpty()) { toast("No valid storyboard pieces selected"); return }
        val choices = arrayOf("Keep original codec (stream copy)", "Re-encode / change video structure")
        android.app.AlertDialog.Builder(this).setTitle("Export selected slides")
            .setSingleChoiceItems(choices, 0) { dialog, which ->
                selectedExportMode = if (which == 0) ExportMode.COPY else ExportMode.REENCODE
                dialog.dismiss()
                if (selectedExportMode == ExportMode.COPY) {
                    pendingExportSegments = chosen
                    showExportFilenameDialog(chosen)
                } else toast("Re-encode export is not implemented yet. Original-codec export is available.")
            }.setNegativeButton("Cancel", null).show()
    }


    private fun showAutoTagSettings() {
        val enabled = android.widget.CheckBox(this).apply {
            text = "Enable Auto tag for exports"
            isChecked = autoTagEnabled
        }
        val customLabel = TextView(this).apply {
            text = "Text to add manually"
            textSize = 14f
        }
        val customInput = EditText(this).apply {
            setSingleLine(true)
            hint = "Optional text to append to the tag"
            setText(autoTagCustomText)
        }
        val automaticLabel = TextView(this).apply {
            text = "Text to use in automatic mode"
            textSize = 14f
        }
        val automaticInput = EditText(this).apply {
            setSingleLine(true)
            hint = "Enter/select the text for Auto tag"
            setText(autoTagAutomaticText)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(8), pad, dp(4))
            addView(enabled, LinearLayout.LayoutParams(-1, dp(44)))
            addView(customLabel, LinearLayout.LayoutParams(-1, dp(28)))
            addView(customInput, LinearLayout.LayoutParams(-1, dp(52)))
            addView(automaticLabel, LinearLayout.LayoutParams(-1, dp(32)))
            addView(automaticInput, LinearLayout.LayoutParams(-1, dp(52)))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Auto tag settings")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                autoTagEnabled = enabled.isChecked
                autoTagCustomText = customInput.text.toString().trim()
                autoTagAutomaticText = automaticInput.text.toString().trim()
                toast(if (autoTagEnabled) "Auto tag enabled" else "Auto tag disabled")
            }
            .show()
    }

    private fun buildAutoTagValue(chosen: List<StorySegment>): String {
        val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val sourceIndexes = chosen.map { it.videoIndex }.distinct()
        val sourcePart = if (sourceIndexes.size > 1) {
            "Video_$date"
        } else {
            val source = videos.getOrNull(sourceIndexes.firstOrNull() ?: -1)?.name ?: "Video"
            "${source.substringBeforeLast('.', source).ifBlank { "Video" }}_$date"
        }
        val code = String.format(java.util.Locale.US, "%03d", java.security.SecureRandom().nextInt(1000))
        val base = "${sourcePart}_$code"
        val parts = listOf(autoTagAutomaticText.trim(), autoTagCustomText.trim())
            .filter { it.isNotBlank() }
        return if (parts.isEmpty()) base else "${parts.joinToString("_")}_$base"
    }

    /** The editable field contains only the base name; the selected output extension is appended by the app. */
    private fun showExportFilenameDialog(chosen: List<StorySegment>) {
        val firstSource = videos.getOrNull(chosen.firstOrNull()?.videoIndex ?: -1)?.name ?: "ReVideos"
        val sourceBase = firstSource.substringBeforeLast('.', firstSource).ifBlank { "ReVideos" }
        val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        // Auto Tag belongs only in MP4 metadata; it must never alter the file name.
        pendingAutoTagValue = if (autoTagEnabled) buildAutoTagValue(chosen) else null
        val suggestedName = if (chosen.map { it.videoIndex }.distinct().size > 1) "Video_$date" else "${sourceBase}_$date"
        val input = EditText(this).apply {
            setSingleLine(true)
            hint = "Output file name (without extension)"
            setText(suggestedName)
            setSelection(text.length)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(8), pad, 0)
            addView(input, LinearLayout.LayoutParams(-1, dp(52)))
            addView(TextView(this@MainActivity).apply {
                text = "The .mp4 extension will be added automatically when saving."
                textSize = 12f
                setPadding(0, dp(6), 0, 0)
            })
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Export file name")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val entered = input.text.toString().trim()
                val cleanBase = entered.replace(Regex("(?i)\\.(mp4|m4v|mov|mkv|webm|avi|3gp)$"), "").trim().trimEnd('.', ' ')
                if (cleanBase.isBlank()) toast("Enter a file name")
                else createExportFile.launch("$cleanBase.mp4")
            }
            .show()
    }

    private fun startStreamCopyExport(destination: Uri) {
        val chosen = pendingExportSegments.toList()
        if (chosen.isEmpty()) return
        val tagForThisExport = pendingAutoTagValue
        pendingAutoTagValue = null
        toast("Saving without changing the original codec…")
        exportExecutor.execute {
            val temp = File(cacheDir, "revideos_export_${System.currentTimeMillis()}.mp4")
            try {
                muxSelectedSegments(chosen, temp)
                tagForThisExport?.let { tag -> writeAutoTagMetadata(temp, tag) }
                contentResolver.openOutputStream(destination, "w")!!.use { output ->
                    temp.inputStream().use { input -> input.copyTo(output) }
                }
                runOnUiThread { toast("Export saved successfully") }
            } catch (e: Exception) {
                runOnUiThread { toast("Export failed: ${e.message ?: "unsupported source format"}") }
                try { contentResolver.delete(destination, null, null) } catch (_: Exception) { }
            } finally { temp.delete() }
        }
    }

    /**
     * Writes the same Auto Tag into the standard QuickTime/MP4 Comment field
     * and into an XML metadata property named com.revideos.autotag. The MP4 media
     * samples are not decoded or re-encoded.
     */
    private fun writeAutoTagMetadata(videoFile: File, tag: String) {
        val isoFile = IsoFile(videoFile.absolutePath)
        try {
            val moov = isoFile.getBoxes(MovieBox::class.java).firstOrNull()
                ?: throw IllegalStateException("MP4 movie metadata box was not found")
            val freeBox = findFreeBox(moov)
            val correctOffsets = needsChunkOffsetCorrection(isoFile)
            val sizeBefore = moov.size
            var moovOffset = 0L
            for (box in isoFile.boxes) {
                if (box.type == "moov") break
                moovOffset += box.size
            }

            val userData = Path.getPath(moov, "udta") as? UserDataBox
                ?: UserDataBox().also { moov.addBox(it) }
            val meta = Path.getPath(userData, "meta") as? MetaBox ?: MetaBox().also {
                val handler = HandlerBox().apply { setHandlerType("mdir") }
                it.addBox(handler)
                userData.addBox(it)
            }
            val itemList = Path.getPath(meta, "ilst") as? AppleItemListBox
                ?: AppleItemListBox().also { meta.addBox(it) }

            val comment = Path.getPath(itemList as Box, "©cmt") as? AppleCommentBox
                ?: AppleCommentBox().also { itemList.addBox(it) }
            comment.setDataCountry(0)
            comment.setDataLanguage(0)
            comment.setValue(tag)

            // XMP is a standards-based extensible metadata container. The
            // property name is exactly com.revideos.autotag.
            val xmpProperty = "<rev:com.revideos.autotag xmlns:rev=\"https://revideos.app/ns/metadata/1.0/\">${
                escapeXml(tag)
            }</rev:com.revideos.autotag>"
            // Replace any old XML box instead of reading XmlBox.xml. In MP4Parser
            // 1.9.56, reading a lazily parsed XML value can dereference a null Reader
            // and abort the export. Auto Tag is our owned property, so write a clean,
            // deterministic XML metadata box without invoking that reader.
            userData.boxes.removeAll { it.type == "xml " }
            val xmlBox = XmlBox().apply {
                xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><rev:metadata xmlns:rev=\"https://revideos.app/ns/metadata/1.0/\">$xmpProperty</rev:metadata>"
            }
            userData.addBox(xmlBox)

            var sizeAfter = moov.size
            var diff = sizeAfter - sizeBefore
            if (freeBox != null && diff > 0 && freeBox.data.limit().toLong() > diff) {
                freeBox.data = ByteBuffer.allocate((freeBox.data.limit() - diff).toInt())
                sizeAfter = moov.size
                diff = sizeAfter - sizeBefore
            }

            if (correctOffsets && diff != 0L) adjustChunkOffsets(moov, diff)

            val moovBytes = ByteArrayOutputStream()
            moov.getBox(Channels.newChannel(moovBytes))
            isoFile.close()

            if (diff > 0L) insertBytesAfter(videoFile, moovOffset, diff)
            RandomAccessFile(videoFile, "rw").use { raf ->
                raf.channel.position(moovOffset)
                val data = ByteBuffer.wrap(moovBytes.toByteArray())
                while (data.hasRemaining()) raf.channel.write(data)
                raf.channel.force(true)
            }
        } finally {
            try { isoFile.close() } catch (_: Exception) { }
        }
    }

    private fun escapeXml(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun needsChunkOffsetCorrection(isoFile: IsoFile): Boolean {
        if (Path.getPath<org.mp4parser.Box>(isoFile, "moov[0]/mvex[0]") != null) return false
        for (box in isoFile.boxes) {
            if (box.type == "moov") return true
            if (box.type == "mdat") return false
        }
        return false
    }

    private fun findFreeBox(container: Container): FreeBox? {
        for (box in container.boxes) {
            if (box is FreeBox) return box
            if (box is Container) findFreeBox(box)?.let { return it }
        }
        return null
    }

    private fun adjustChunkOffsets(movie: MovieBox, correction: Long) {
        val offsets = mutableListOf<ChunkOffsetBox>()
        offsets.addAll(Path.getPaths(movie as Box, "trak/mdia/minf/stbl/stco"))
        offsets.addAll(Path.getPaths(movie as Box, "trak/mdia/minf/stbl/co64"))
        offsets.forEach { box ->
            val values = box.chunkOffsets
            for (i in values.indices) values[i] += correction
            box.chunkOffsets = values
        }
    }

    private fun insertBytesAfter(file: File, position: Long, byteCount: Long) {
        require(byteCount > 0L)
        val tail = File.createTempFile("revideos_mp4_tail_", ".tmp", cacheDir)
        try {
            RandomAccessFile(file, "r").use { source ->
                FileOutputStream(tail).use { target ->
                    source.channel.position(position)
                    var copied = 0L
                    val total = source.channel.size() - position
                    while (copied < total) {
                        val count = source.channel.transferTo(position + copied, total - copied, target.channel)
                        if (count <= 0L) throw IllegalStateException("Could not preserve MP4 media data")
                        copied += count
                    }
                }
            }
            RandomAccessFile(file, "rw").use { destination ->
                FileInputStream(tail).use { source ->
                    destination.channel.position(position + byteCount)
                    var copied = 0L
                    val total = source.channel.size()
                    while (copied < total) {
                        val count = source.channel.transferTo(copied, total - copied, destination.channel)
                        if (count <= 0L) throw IllegalStateException("Could not insert MP4 metadata")
                        copied += count
                    }
                    destination.channel.force(true)
                }
            }
        } finally {
            tail.delete()
        }
    }

    private fun muxSelectedSegments(chosen: List<StorySegment>, output: File) {
        require(chosen.isNotEmpty()) { "No selected pieces" }
        val reference = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            reference.setDataSource(this, videos[chosen.first().videoIndex].uri, null)
            val referenceFormats = (0 until reference.trackCount).map { reference.getTrackFormat(it) }
            val trackMap = IntArray(reference.trackCount) { -1 }
            for (i in referenceFormats.indices) {
                val mime = referenceFormats[i].getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    if (muxer == null) muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    trackMap[i] = muxer!!.addTrack(referenceFormats[i])
                }
            }
            val writer = muxer ?: throw IllegalStateException("No supported audio/video tracks")

            // Verify every source before starting the muxer. Stream copy cannot safely
            // combine files with differing track layouts or codec initialization data.
            for (sourceIndex in chosen.map { it.videoIndex }.distinct()) {
                val check = MediaExtractor()
                try {
                    check.setDataSource(this, videos[sourceIndex].uri, null)
                    val formats = (0 until check.trackCount).map { check.getTrackFormat(it) }
                    if (!sameTrackFormats(referenceFormats, formats)) {
                        throw IllegalStateException("Videos have incompatible codec/track settings; re-encoding is required.")
                    }
                } finally { check.release() }
            }

            writer.start()
            val buffer = java.nio.ByteBuffer.allocate(8 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var outputBaseUs = 0L
            for (segment in chosen) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(this, videos[segment.videoIndex].uri, null)
                    for (track in trackMap.indices) if (trackMap[track] >= 0) extractor.selectTrack(track)
                    extractor.seekTo(segment.startMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var firstSampleUs = -1L
                    var lastSampleUs = 0L
                    while (true) {
                        val track = extractor.sampleTrackIndex
                        val sampleTime = extractor.sampleTime
                        if (track < 0 || sampleTime < 0L || sampleTime > segment.endMs * 1000L) break
                        if (track in trackMap.indices && trackMap[track] >= 0) {
                            if (firstSampleUs < 0L) firstSampleUs = sampleTime
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
                            if (size > buffer.capacity()) throw IllegalStateException("Sample exceeds export buffer")
                            if (size > 0) {
                                val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                info.set(0, size, outputBaseUs + (sampleTime - firstSampleUs).coerceAtLeast(0L), flags)
                                writer.writeSampleData(trackMap[track], buffer, info)
                                lastSampleUs = max(lastSampleUs, sampleTime - firstSampleUs)
                            }
                        }
                        if (!extractor.advance()) break
                    }
                    outputBaseUs += max(1_000L, lastSampleUs + 1_000L)
                } finally { extractor.release() }
            }
            writer.stop()
        } finally {
            try { muxer?.release() } catch (_: Exception) { }
            reference.release()
        }
    }

    private fun sameTrackFormats(a: List<MediaFormat>, b: List<MediaFormat>): Boolean {
        if (a.size != b.size) return false
        val integerKeys = listOf(
            MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT, MediaFormat.KEY_FRAME_RATE,
            MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT, MediaFormat.KEY_PROFILE,
            MediaFormat.KEY_LEVEL
        )
        for (i in a.indices) {
            val left = a[i]
            val right = b[i]
            if (left.getString(MediaFormat.KEY_MIME) != right.getString(MediaFormat.KEY_MIME)) return false
            for (key in integerKeys) {
                val lv = try { if (left.containsKey(key)) left.getInteger(key) else null } catch (_: Exception) { null }
                val rv = try { if (right.containsKey(key)) right.getInteger(key) else null } catch (_: Exception) { null }
                if (lv != rv) return false
            }
            for (key in listOf("csd-0", "csd-1", "csd-2")) {
                val lb = try { left.getByteBuffer(key)?.duplicate() } catch (_: Exception) { null }
                val rb = try { right.getByteBuffer(key)?.duplicate() } catch (_: Exception) { null }
                if ((lb == null) != (rb == null)) return false
                if (lb != null && rb != null) {
                    if (lb.remaining() != rb.remaining()) return false
                    while (lb.hasRemaining()) if (lb.get() != rb.get()) return false
                }
            }
        }
        return true
    }

    private fun armSlidePlaybackAndToggle() {
        if (!slidePlaybackArmed) {
            slidePlaybackArmed = true
            val p = player
            if (p == null) {
                if (videos.isNotEmpty()) playVideo(0, 0L) else toast("Import a video first")
            } else {
                p.play()
            }
            toast("Slide playback enabled")
            return
        }
        togglePlayback()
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

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingVideoIntent(intent)
    }

    override fun onStop() { super.onStop(); player?.pause() }
    override fun onDestroy() {
        clearRepeatABState()
        pendingCoverBitmap?.recycle(); pendingCoverBitmap = null
        cancelThumbnailTasks(); thumbExecutor.shutdownNow(); metadataExecutor.shutdownNow()
        playerView.player = null; player?.release(); player = null
        exportExecutor.shutdown()
        super.onDestroy()
    }
}


/**
 * Always-visible storyboard scrollbar matching the yellow handle in the
 * approved reference. The handle follows RecyclerView scroll position and
 * can be dragged directly; tapping the track pages toward that position.
 */
private class StoryboardScrollbar(
    context: android.content.Context,
    private val recyclerView: RecyclerView
) : View(context) {
    private val density = resources.displayMetrics.density
    private val trackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88485B76.toInt()
        style = android.graphics.Paint.Style.FILL
    }
    private val thumbPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFC21A.toInt()
        style = android.graphics.Paint.Style.FILL
    }
    private val gripPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6D5100.toInt()
        strokeWidth = 1.5f * density
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    private var dragging = false
    private var dragOffset = 0f
    private var thumbTop = 0f
    private var thumbHeight = 0f
    private val minThumb = 48f * density
    private val horizontalInset = 2f * density

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val trackLeft = horizontalInset
        val trackRight = w - horizontalInset
        val trackTop = 2f * density
        val trackBottom = h - 2f * density
        val trackHeight = (trackBottom - trackTop).coerceAtLeast(1f)
        val range = recyclerView.computeVerticalScrollRange()
        val extent = recyclerView.computeVerticalScrollExtent()
        val offset = recyclerView.computeVerticalScrollOffset()
        val scrollable = range > extent && range > 0

        canvas.drawRoundRect(
            trackLeft, trackTop, trackRight, trackBottom,
            5f * density, 5f * density, trackPaint
        )
        thumbHeight = if (scrollable) {
            (trackHeight * extent.toFloat() / range.toFloat())
                .coerceAtLeast(minThumb).coerceAtMost(trackHeight)
        } else {
            // Keep the yellow handle visible even when the storyboard fits.
            trackHeight
        }
        val maxTop = trackBottom - thumbHeight
        val maxOffset = (range - extent).coerceAtLeast(1)
        thumbTop = if (scrollable) {
            trackTop + (maxTop - trackTop) * (offset.toFloat() / maxOffset)
        } else trackTop
        canvas.drawRoundRect(
            trackLeft, thumbTop, trackRight, thumbTop + thumbHeight,
            7f * density, 7f * density, thumbPaint
        )
        val centerX = (trackLeft + trackRight) / 2f
        val centerY = thumbTop + thumbHeight / 2f
        for (line in -1..1) {
            val y = centerY + line * 3.5f * density
            canvas.drawLine(centerX - 2.2f * density, y, centerX + 2.2f * density, y, gripPaint)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidate()
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        val range = recyclerView.computeVerticalScrollRange()
        val extent = recyclerView.computeVerticalScrollExtent()
        if (range <= extent || range <= 0) return false
        val trackTop = 2f * density
        val trackBottom = height - 2f * density
        val trackHeight = (trackBottom - trackTop).coerceAtLeast(1f)
        val effectiveThumbHeight = thumbHeight.coerceAtLeast(minThumb).coerceAtMost(trackHeight)
        val maxTop = (trackBottom - effectiveThumbHeight).coerceAtLeast(trackTop)
        val maxOffset = (range - extent).coerceAtLeast(1)

        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val y = event.y
                val insideThumb = y >= thumbTop && y <= thumbTop + effectiveThumbHeight
                if (insideThumb) {
                    dragging = true
                    dragOffset = y - thumbTop
                } else {
                    dragging = true
                    dragOffset = effectiveThumbHeight / 2f
                    val targetTop = (y - dragOffset).coerceIn(trackTop, maxTop)
                    val fraction = if (maxTop <= trackTop) 0f else (targetTop - trackTop) / (maxTop - trackTop)
                    recyclerView.scrollBy(0, ((range - extent) * fraction).toInt() - recyclerView.computeVerticalScrollOffset())
                }
                invalidate()
                return true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val targetTop = (event.y - dragOffset).coerceIn(trackTop, maxTop)
                val fraction = if (maxTop <= trackTop) 0f else (targetTop - trackTop) / (maxTop - trackTop)
                val targetOffset = ((range - extent) * fraction).toInt()
                recyclerView.scrollBy(0, targetOffset - recyclerView.computeVerticalScrollOffset())
                invalidate()
                return true
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                val wasDragging = dragging
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return wasDragging
            }
        }
        return true
    }
}

/**
 * A storyboard cell with a fixed width-to-height ratio. GridLayoutManager
 * supplies the exact width for each span; deriving height from that width
 * keeps every tile aligned for 1–15 columns and after runtime changes.
 */
private class StoryboardTileView(context: android.content.Context) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val targetHeight = (width * HEIGHT_RATIO).toInt()
            .coerceAtLeast((42f * resources.displayMetrics.density).toInt())
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.EXACTLY)
        )
        setMeasuredDimension(measuredWidth, targetHeight)
    }

    companion object {
        const val HEIGHT_RATIO = 0.68f
    }
}

private class StoryboardAdapter(
    private val items: MutableList<StorySegment>,
    private val onPlaySegment: (StorySegment) -> Unit
) : RecyclerView.Adapter<StoryboardAdapter.SegmentHolder>() {
    private val selected = linkedSetOf<Long>()
    private var filteredVideoIndex: Int? = null
    // The latest selection group is the anchor for subsequent long-press ranges.
    private var lastGroupAnchorId: Long? = null
    private var lastGroupIds = linkedSetOf<Long>()
    private var lastGroupStart = -1
    private var lastGroupEnd = -1
    // First endpoint for the two-long-press group deselection gesture.
    private var pendingDeselectAnchorId: Long? = null
    class SegmentHolder(val frame: FrameLayout) : RecyclerView.ViewHolder(frame) {
        var pinkAnimator: android.animation.ObjectAnimator? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SegmentHolder {
        // Derive each tile's height from the width actually assigned by
        // GridLayoutManager, not from the device's screen width.
        val frame = StoryboardTileView(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setBackgroundColor(0xFF1A2D4B.toInt())
        }
        return SegmentHolder(frame)
    }

    override fun onBindViewHolder(holder: SegmentHolder, position: Int) {
        val visible = visibleItems()
        val segment = visible.getOrNull(position) ?: return
        val ctx = holder.frame.context
        holder.pinkAnimator?.cancel()
        holder.pinkAnimator = null
        holder.frame.removeAllViews()
        holder.frame.setBackgroundColor(if (segment.id in selected) 0xFF526C8D.toInt() else 0xFF1A2D4B.toInt())
        // The tile view measures itself from its real allocated width.
        // Avoid stale RecyclerView/screen-width calculations after span changes.
        val density = ctx.resources.displayMetrics.density
        val recycler = holder.frame.parent as? RecyclerView
        val columns = (recycler?.layoutManager as? GridLayoutManager)?.spanCount ?: 5
        val measuredWidth = holder.frame.width.takeIf { it > 0 }
            ?: ((recycler?.width?.takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels) / columns)
        val cellWidth = measuredWidth
        val cellHeight = (cellWidth * StoryboardTileView.HEIGHT_RATIO).toInt()
            .coerceAtLeast((42f * density).toInt())
        if (segment.videoIndex >= 0) {
            val image = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF20395F.toInt())
                setImageBitmap(segment.thumbnail)
                contentDescription = segment.videoName
            }
            // The thumbnail occupies the complete tile and receives touch events
            // before the parent FrameLayout. Handle ordinary taps here explicitly;
            // otherwise a tap on the image may never reach the tile's click listener.
            image.isClickable = true
            image.isLongClickable = true
            image.setOnClickListener { handleTap(segment) }
            image.setOnLongClickListener {
                handleRangeLongPress(segment)
                true
            }
            holder.frame.addView(image, FrameLayout.LayoutParams(-1, -1))
        }
        val firstForVideo = segment.videoIndex >= 0 && items.firstOrNull { it.videoIndex == segment.videoIndex }?.id == segment.id
        // The pink marker remains steady; only the yellow "First" label blinks.
        if (firstForVideo) {
            val marker = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xFFFF82B8.toInt()) // Slightly stronger pink than the previous marker.
                    cornerRadius = 4f * density
                }
            }
            val firstLabel = TextView(ctx).apply {
                text = "First"
                textSize = 9f
                setTextColor(0xFFFFEB3B.toInt())
                gravity = Gravity.CENTER
                setPadding((2f * density).toInt(), 0, (2f * density).toInt(), 0)
            }
            holder.pinkAnimator = android.animation.ObjectAnimator.ofFloat(firstLabel, View.ALPHA, 0.15f, 1f).apply {
                duration = 900L
                repeatCount = android.animation.ValueAnimator.INFINITE
                repeatMode = android.animation.ValueAnimator.REVERSE
                start()
            }
            marker.addView(firstLabel, LinearLayout.LayoutParams(-1, -1))
            marker.isClickable = false
            marker.isFocusable = false
            holder.frame.addView(
                marker,
                FrameLayout.LayoutParams((34f * density).toInt(), (10f * density).toInt(), Gravity.TOP or Gravity.START)
            )
        }
        // A clear border is rendered above the thumbnail so selection remains
        // visible regardless of the image colors or tile background.
        if (segment.id in selected) {
            val selectionBorder = View(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.TRANSPARENT)
                    setStroke((3f * density).toInt().coerceAtLeast(2), 0xFFFFD54F.toInt())
                }
                isClickable = false
                isFocusable = false
            }
            holder.frame.addView(selectionBorder, FrameLayout.LayoutParams(-1, -1))
        }
        holder.frame.setOnClickListener { handleTap(segment) }
        holder.frame.setOnLongClickListener {
            handleRangeLongPress(segment)
            true
        }
    }

    private fun resetLastGroup() {
        lastGroupAnchorId = null
        lastGroupIds.clear()
        lastGroupStart = -1
        lastGroupEnd = -1
        pendingDeselectAnchorId = null
    }

    private fun handleTap(segment: StorySegment) {
        if (segment.videoIndex < 0) return
        if (!selected.add(segment.id)) selected.remove(segment.id)
        resetLastGroup()
        val visible = visibleItems().filter { it.videoIndex >= 0 }
        val index = visible.indexOfFirst { it.id == segment.id }
        if (index >= 0 && segment.id in selected) {
            lastGroupAnchorId = segment.id
            lastGroupIds.add(segment.id)
            lastGroupStart = index
            lastGroupEnd = index
        }
        notifyDataSetChanged()
        onPlaySegment(segment)
    }

    private fun handleRangeLongPress(target: StorySegment) {
        if (target.videoIndex < 0) return
        val visible = visibleItems().filter { it.videoIndex >= 0 }
        val targetIndex = visible.indexOfFirst { it.id == target.id }
        if (targetIndex < 0) return

        // With no selection, a long-press alone selects from the first slide.
        if (selected.isEmpty()) {
            resetLastGroup()
            for (i in 0..targetIndex) {
                selected.add(visible[i].id)
                lastGroupIds.add(visible[i].id)
            }
            lastGroupStart = 0
            lastGroupEnd = targetIndex
            lastGroupAnchorId = target.id
            notifyDataSetChanged()
            return
        }

        // Deselect a selected group by long-pressing its first endpoint and
        // then its last endpoint. A second long-press on the same tile keeps
        // the familiar single-item deselection behavior.
        if (target.id in selected) {
            val pendingId = pendingDeselectAnchorId
            if (pendingId == null) {
                pendingDeselectAnchorId = target.id
                notifyDataSetChanged()
                return
            }
            val anchorIndex = visible.indexOfFirst { it.id == pendingId }
            if (anchorIndex >= 0) {
                val from = minOf(anchorIndex, targetIndex)
                val to = maxOf(anchorIndex, targetIndex)
                for (i in from..to) selected.remove(visible[i].id)
                resetLastGroup()
                notifyDataSetChanged()
                return
            }
            pendingDeselectAnchorId = target.id
            notifyDataSetChanged()
            return
        }
        // Touching an unselected endpoint cancels a pending deselection and
        // continues with the normal range-selection gesture below.
        pendingDeselectAnchorId = null

        // A new unselected endpoint extends from the most recently selected
        // group anchor. Earlier, separate groups remain selected.
        val anchorIndex = lastGroupAnchorId?.let { id -> visible.indexOfFirst { it.id == id } }
            ?.takeIf { it >= 0 }
            ?: selected.mapNotNull { id -> visible.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
                .maxOrNull()
            ?: targetIndex
        val from = minOf(anchorIndex, targetIndex)
        val to = maxOf(anchorIndex, targetIndex)
        val previousGroup = lastGroupIds.toSet()
        val newGroup = linkedSetOf<Long>()
        for (i in from..to) {
            val id = visible[i].id
            selected.add(id)
            newGroup.add(id)
        }
        // Keep the previous latest group as part of the expanded group.
        newGroup.addAll(previousGroup)
        lastGroupIds = newGroup
        lastGroupStart = minOf(lastGroupStart.takeIf { it >= 0 } ?: from, from)
        lastGroupEnd = maxOf(lastGroupEnd, to)
        lastGroupAnchorId = target.id
        notifyDataSetChanged()
    }

    override fun onViewRecycled(holder: SegmentHolder) {
        holder.pinkAnimator?.cancel()
        holder.pinkAnimator = null
        holder.frame.removeAllViews()
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = visibleItems().size
    fun visibleItemsSnapshot(): List<StorySegment> = visibleItems()
    fun visiblePositionOf(id: Long): Int = visibleItems().indexOfFirst { it.id == id }
    fun selectedIds(): Set<Long> = selected.filter { id -> items.any { it.id == id && it.videoIndex >= 0 } }.toSet()
    fun visibleSelectableCount(): Int = visibleItems().count { it.videoIndex >= 0 }
    fun selectAll() { resetLastGroup(); selected.clear(); visibleItems().filter { it.videoIndex >= 0 }.forEach { selected.add(it.id) }; notifyDataSetChanged() }
    fun clearSelection() { resetLastGroup(); selected.clear(); notifyDataSetChanged() }
    fun selectRange(startInclusive: Int, endInclusive: Int) {
        val valid = visibleItems().filter { it.videoIndex >= 0 }
        if (valid.isEmpty()) return
        valid.subList(startInclusive.coerceIn(0, valid.lastIndex), (endInclusive + 1).coerceIn(1, valid.size))
            .forEach { selected.add(it.id) }
        notifyDataSetChanged()
    }
    fun invertSelection() {
        resetLastGroup()
        visibleItems().filter { it.videoIndex >= 0 }.forEach { item ->
            if (item.id in selected) selected.remove(item.id) else selected.add(item.id)
        }
        notifyDataSetChanged()
    }
    fun clearFilter() { filteredVideoIndex = null }
    private var cursorId: Long? = null
    fun moveSelectionCursor(direction: Int) {
        val visible = visibleItems().filter { it.videoIndex >= 0 }
        if (visible.isEmpty()) return
        val current = visible.indexOfFirst { it.id == cursorId }.let { if (it < 0) 0 else it }
        val next = (current + direction).coerceIn(0, visible.lastIndex)
        cursorId = visible[next].id
        notifyDataSetChanged()
    }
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
