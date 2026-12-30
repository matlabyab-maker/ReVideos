package com.revideos.app

import android.net.Uri
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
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
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

data class VideoEntry(val uri: Uri, val name: String)

class MainActivity : ComponentActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var grid: RecyclerView
    private lateinit var emptyLabel: TextView
    private lateinit var adapter: VideoAdapter
    private val videos = mutableListOf<VideoEntry>()
    // Three independent workers decode storyboard preview frames concurrently.
    private val storyboardProcessors = Executors.newFixedThreadPool(3)
    private var selectedIndex = -1

    private val pickVideos = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        var added = 0
        uris.forEach { uri ->
            try {
                contentResolver.takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) { }
            if (videos.none { it.uri == uri }) {
                val name = queryDisplayName(uri) ?: "Video ${videos.size + 1}"
                videos.add(VideoEntry(uri, name))
                added++
            }
        }
        adapter.notifyDataSetChanged()
        updateEmptyState()
        if (selectedIndex < 0 && videos.isNotEmpty()) playAt(0)
        Toast.makeText(this, "$added video(s) imported", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
        adapter = VideoAdapter(this, videos, storyboardProcessors, { index -> playAt(index) }, { index ->
            removeVideo(index)
        })
        grid.adapter = adapter
        updateEmptyState()
    }

    private fun buildInterface() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101D36.toInt())
        }

        val topScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFFE8E5DC.toInt())
        }
        topBar.addView(toolButton("Import\nVideos") { pickVideos.launch(arrayOf("video/*")) })
        topBar.addView(toolButton("Export\nVideos") {
            Toast.makeText(this, "Export tools will be added in a later stage", Toast.LENGTH_SHORT).show()
        })
        topBar.addView(toolButton("Delete") { deleteSelected() }, LinearLayout.LayoutParams(dp(86), dp(72)))
        topBar.addView(toolButton("On Video\nText") { comingSoon() })
        topBar.addView(toolButton("Make By\nNoise • Blur") { comingSoon() })
        topBar.addView(toolButton("Edit\nColor • Light") { comingSoon() })
        topBar.addView(toolButton("ReDo\nUnDo") { comingSoon() })
        topBar.addView(toolButton("Tracks") { comingSoon() })
        topBar.addView(toolButton("Crop • Resize\nRatio") { comingSoon() })
        topBar.addView(toolButton("Merge\nJoin") { comingSoon() })
        topScroll.addView(topBar)
        page.addView(topScroll, LinearLayout.LayoutParams(-1, dp(72)))

        val previewFrame = FrameLayout(this).apply {
            setBackgroundColor(0xFF05080D.toInt())
        }
        playerView = PlayerView(this).apply {
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setBackgroundColor(0xFF05080D.toInt())
        }
        previewFrame.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        emptyLabel = TextView(this).apply {
            text = "Import videos to start"
            textSize = 16f
            setTextColor(0xFFE6EAF2.toInt())
            gravity = Gravity.CENTER
        }
        previewFrame.addView(emptyLabel, FrameLayout.LayoutParams(-1, -1))
        page.addView(previewFrame, LinearLayout.LayoutParams(-1, 0, 1.15f))

        val controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFFE8E5DC.toInt())
        }
        controlRow.addView(toolButton("Play /\nPause") { togglePlayback() }, LinearLayout.LayoutParams(0, dp(58), 1f))
        controlRow.addView(toolButton("Next\nVideo") { playNext() }, LinearLayout.LayoutParams(0, dp(58), 1f))
        controlRow.addView(toolButton("Speed") { showSpeedOptions() }, LinearLayout.LayoutParams(0, dp(58), 1f))
        controlRow.addView(toolButton("Select\nAll") { selectAllHint() }, LinearLayout.LayoutParams(0, dp(58), 1f))
        controlRow.addView(toolButton("Unselect\nAll") { adapter.clearSelection() }, LinearLayout.LayoutParams(0, dp(58), 1f))
        page.addView(controlRow, LinearLayout.LayoutParams(-1, dp(58)))

        val listHeader = TextView(this).apply {
            text = "VIDEOS  •  Tap a tile to play  •  Long press to select"
            textSize = 12f
            setTextColor(0xFFE9EDF6.toInt())
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(0xFF172846.toInt())
        }
        page.addView(listHeader, LinearLayout.LayoutParams(-1, dp(30)))

        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 5)
            setBackgroundColor(0xFF101D36.toInt())
            setPadding(0, 0, 0, 0)
            clipToPadding = true
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1.85f))
        setContentView(page)
    }

    private fun toolButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(0xFF9A6427.toInt())
            setBackgroundColor(0xFFE8E5DC.toInt())
            setPadding(dp(2), 0, dp(2), 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(dp(78), dp(72)).apply {
                setMargins(dp(1), 0, dp(1), 0)
            }
        }

    private fun playAt(index: Int) {
        if (index !in videos.indices) return
        selectedIndex = index
        if (player == null) {
            player = ExoPlayer.Builder(this).build().also {
                playerView.player = it
                it.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        // PlayerView owns the playback controls.
                    }
                })
            }
        }
        player?.setMediaItem(MediaItem.fromUri(videos[index].uri))
        player?.prepare()
        player?.playWhenReady = true
        adapter.setPlaying(index)
        emptyLabel.visibility = View.GONE
    }

    private fun togglePlayback() {
        val p = player
        if (p == null) {
            if (videos.isNotEmpty()) playAt(0)
            else Toast.makeText(this, "Import a video first", Toast.LENGTH_SHORT).show()
        } else if (p.isPlaying) p.pause() else p.play()
    }

    private fun playNext() {
        if (videos.isEmpty()) return
        playAt((selectedIndex + 1).mod(videos.size))
    }

    private fun removeVideo(index: Int) {
        if (index !in videos.indices) return
        val wasPlaying = index == selectedIndex
        videos.removeAt(index)
        if (videos.isEmpty()) {
            selectedIndex = -1
            player?.stop()
            emptyLabel.visibility = View.VISIBLE
        } else if (wasPlaying) {
            selectedIndex = -1
            playAt(index.coerceAtMost(videos.lastIndex))
        } else if (index < selectedIndex) {
            selectedIndex--
        }
        adapter.notifyDataSetChanged()
        updateEmptyState()
    }

    private fun deleteSelected() {
        val selected = adapter.selectedPositions().sortedDescending()
        if (selected.isEmpty()) {
            Toast.makeText(this, "Long-press video tiles to select them", Toast.LENGTH_SHORT).show()
            return
        }
        selected.forEach { removeVideo(it) }
        adapter.clearSelection()
    }

    private fun updateEmptyState() {
        emptyLabel.visibility = if (videos.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
    }

    private fun showSpeedOptions() {
        val speeds = arrayOf("0.5×", "0.75×", "1.0×", "1.25×", "1.5×", "2.0×")
        android.app.AlertDialog.Builder(this)
            .setTitle("Playback speed")
            .setItems(speeds) { _, which ->
                val values = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
                player?.setPlaybackSpeed(values[which])
            }.show()
    }

    private fun selectAllHint() {
        adapter.selectAll()
        Toast.makeText(this, "${adapter.itemCount} videos selected", Toast.LENGTH_SHORT).show()
    }

    private fun comingSoon() {
        Toast.makeText(this, "This editing tool will be implemented in a later stage", Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onStart() {
        super.onStart()
        if (player == null) return
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        playerView.player = null
        player?.release()
        player = null
        storyboardProcessors.shutdownNow()
        super.onDestroy()
    }
}

private class VideoAdapter(
    private val context: android.content.Context,
    private val items: List<VideoEntry>,
    private val processors: java.util.concurrent.ExecutorService,
    private val onClick: (Int) -> Unit,
    private val onDelete: (Int) -> Unit
) : RecyclerView.Adapter<VideoAdapter.VideoHolder>() {
    private val selected = linkedSetOf<Int>()
    private var playingIndex = -1
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbnailCache = object : android.util.LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    class VideoHolder(val frame: FrameLayout) : RecyclerView.ViewHolder(frame)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoHolder {
        val frame = FrameLayout(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (parent.resources.displayMetrics.density * 92).toInt()
            )
            setPadding(0, 0, 0, 0)
            setBackgroundColor(0xFF20395F.toInt())
        }
        return VideoHolder(frame)
    }

    override fun onBindViewHolder(holder: VideoHolder, position: Int) {
        val entry = items[position]
        val key = entry.uri.toString()
        holder.frame.removeAllViews()
        holder.frame.setPadding(0, 0, 0, 0)
        holder.frame.setBackgroundColor(
            if (position == playingIndex) 0xFF345B87.toInt()
            else if (selected.contains(position)) 0xFF526C8D.toInt()
            else 0xFF1A2D4B.toInt()
        )

        val thumbnail = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF1A2D4B.toInt())
            tag = key
        }
        holder.frame.addView(thumbnail, FrameLayout.LayoutParams(-1, -1))

        val cached = thumbnailCache.get(key)
        if (cached != null) {
            thumbnail.setImageBitmap(cached)
        } else {
            // Keep a visible placeholder while one of the three workers extracts a frame.
            val placeholder = TextView(context).apply {
                text = "▶"
                textSize = 35f
                gravity = Gravity.CENTER
                setTextColor(0xFF9CBDE8.toInt())
                setBackgroundColor(0xFF1A2D4B.toInt())
            }
            holder.frame.addView(placeholder, FrameLayout.LayoutParams(-1, -1))
            processors.execute {
                var bitmap: Bitmap? = null
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, entry.uri)
                    val durationMs = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L
                    val timeUs = (durationMs.coerceAtLeast(0L) * 500L)
                    val fullFrame = retriever.getFrameAtTime(
                        timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )
                    if (fullFrame != null) {
                        val scaledWidth = 320
                        val scaledHeight = (fullFrame.height.toFloat() *
                            scaledWidth / fullFrame.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
                        bitmap = Bitmap.createScaledBitmap(
                            fullFrame, scaledWidth, scaledHeight, true
                        )
                        if (bitmap !== fullFrame) fullFrame.recycle()
                    }
                } catch (_: Exception) {
                    // A missing/unsupported URI keeps its play placeholder.
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }
                val decoded = bitmap
                if (decoded != null) {
                    thumbnailCache.put(key, decoded)
                    mainHandler.post {
                        if (thumbnail.tag == key) {
                            thumbnail.setImageBitmap(decoded)
                            // The placeholder is the next child only while no bitmap was available.
                            if (holder.frame.childCount > 1 &&
                                holder.frame.getChildAt(1) is TextView) {
                                holder.frame.removeViewAt(1)
                            }
                        }
                    }
                }
            }
        }

        val number = TextView(context).apply {
            text = "${position + 1}"
            textSize = 10f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(3, 0, 0, 1)
            setBackgroundColor(0x66000000)
        }
        holder.frame.addView(number, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START
        ))
        if (selected.contains(position)) {
            val mark = TextView(context).apply {
                text = "✓"
                textSize = 14f
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(4, 0, 4, 0)
                setBackgroundColor(0xCC16834A.toInt())
            }
            holder.frame.addView(mark, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ))
        }
        holder.frame.setOnClickListener { onClick(holder.bindingAdapterPosition) }
        holder.frame.setOnLongClickListener {
            val current = holder.bindingAdapterPosition
            if (current != RecyclerView.NO_POSITION) {
                if (!selected.add(current)) selected.remove(current)
                notifyItemChanged(current)
            }
            true
        }
    }

    override fun getItemCount(): Int = items.size

    fun setPlaying(index: Int) {
        val old = playingIndex
        playingIndex = index
        if (old >= 0) notifyItemChanged(old)
        if (index >= 0) notifyItemChanged(index)
    }

    fun selectedPositions(): Set<Int> = selected.toSet()

    fun clearSelection() {
        val old = selected.toList()
        selected.clear()
        old.forEach { if (it in items.indices) notifyItemChanged(it) }
    }

    fun selectAll() {
        selected.clear()
        items.indices.forEach { selected.add(it) }
        notifyDataSetChanged()
    }
}
