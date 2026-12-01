// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
package app.wewe.library

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.wewe.Prefs
import app.wewe.R
import app.wewe.player.PlayerActivity
import app.wewe.sync.Invite
import app.wewe.sync.formatTime
import app.wewe.sync.parseInvite
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.snackbar.Snackbar
import java.util.concurrent.Executors

data class VideoItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val folder: String,
    val durationMs: Long,
    val size: Long,
)

/** Local video library grouped by folder. */
class MainActivity : AppCompatActivity() {

    private lateinit var list: RecyclerView
    private lateinit var toolbar: MaterialToolbar
    private lateinit var prefs: Prefs
    private val adapter = Adapter()
    private var folders: Map<String, List<VideoItem>> = emptyMap()
    private var openFolder: String? = null

    /** Set when the app was opened from an invite link; the next video picked joins this room. */
    private var pendingInvite: Invite? = null
    private var inviteBar: Snackbar? = null

    private val thumbs = object : LruCache<Long, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    private val io = Executors.newFixedThreadPool(3)

    private val videoPermission =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

    private val requestPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) loadLibrary() else showEmpty(getString(R.string.permission_needed), showGrant = true)
    }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
            }
            play(uri, null)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        toolbar = findViewById(R.id.toolbar)
        toolbar.inflateMenu(R.menu.main)
        toolbar.setOnMenuItemClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.how_it_works)
                .setMessage(R.string.how_it_works_body)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            true
        }
        toolbar.setNavigationOnClickListener { showFolders() }

        list = findViewById(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<View>(R.id.fabOpen).setOnClickListener { openDocument.launch(arrayOf("video/*")) }
        findViewById<View>(R.id.btnGrant).setOnClickListener { requestPermission.launch(videoPermission) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (openFolder != null) showFolders() else finish()
            }
        })

        if (ContextCompat.checkSelfPermission(this, videoPermission) == PackageManager.PERMISSION_GRANTED) loadLibrary()
        else requestPermission.launch(videoPermission)

        handleInvite(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInvite(intent)
    }

    private fun handleInvite(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val invite = intent.dataString?.let { parseInvite(it) } ?: return
        pendingInvite = invite
        inviteBar?.dismiss()
        inviteBar = Snackbar.make(
            findViewById(R.id.list),
            getString(R.string.invite_pick_movie, invite.room),
            Snackbar.LENGTH_INDEFINITE,
        ).setAction(R.string.cancel) { pendingInvite = null }.also { it.show() }
    }

    override fun onResume() {
        super.onResume()
        adapter.notifyDataSetChanged() // refresh resume progress bars
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun loadLibrary() {
        io.execute {
            val items = queryVideos()
            runOnUiThread {
                folders = items.groupBy { it.folder }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
                if (items.isEmpty()) showEmpty(getString(R.string.no_videos), showGrant = false)
                else {
                    findViewById<View>(R.id.empty).visibility = View.GONE
                    openFolder?.takeIf { folders.containsKey(it) }?.let { showFolder(it) } ?: showFolders()
                }
            }
        }
    }

    private fun queryVideos(): List<VideoItem> {
        val out = mutableListOf<VideoItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
        )
        contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, null, null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out += VideoItem(
                    id = id,
                    uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                    name = c.getString(1) ?: "Video",
                    folder = c.getString(2) ?: "Videos",
                    durationMs = c.getLong(3),
                    size = c.getLong(4),
                )
            }
        }
        return out
    }

    private fun showEmpty(text: String, showGrant: Boolean) {
        findViewById<View>(R.id.empty).visibility = View.VISIBLE
        findViewById<TextView>(R.id.emptyText).text = text
        findViewById<View>(R.id.btnGrant).visibility = if (showGrant) View.VISIBLE else View.GONE
        adapter.submit(emptyList())
    }

    private fun showFolders() {
        openFolder = null
        toolbar.title = getString(R.string.app_name)
        toolbar.navigationIcon = null
        adapter.submit(folders.map { (name, vids) -> Row.Folder(name, vids.size) })
    }

    private fun showFolder(name: String) {
        openFolder = name
        toolbar.title = name
        toolbar.setNavigationIcon(R.drawable.ic_back)
        adapter.submit(folders[name].orEmpty().map { Row.Video(it) })
        list.scrollToPosition(0)
    }

    private fun play(uri: Uri, title: String?) {
        val i = Intent(this, PlayerActivity::class.java).setData(uri).putExtra(PlayerActivity.EXTRA_TITLE, title)
        pendingInvite?.let {
            i.putExtra(PlayerActivity.EXTRA_JOIN_SERVER, it.server).putExtra(PlayerActivity.EXTRA_JOIN_ROOM, it.room)
        }
        pendingInvite = null
        inviteBar?.dismiss()
        startActivity(i)
    }

    private fun loadThumb(item: VideoItem, into: ImageView) {
        into.tag = item.id
        thumbs.get(item.id)?.let { into.setImageBitmap(it); return }
        into.setImageDrawable(null)
        io.execute {
            val bmp = try {
                if (Build.VERSION.SDK_INT >= 29) contentResolver.loadThumbnail(item.uri, Size(320, 180), null)
                else @Suppress("DEPRECATION") MediaStore.Video.Thumbnails.getThumbnail(
                    contentResolver, item.id, MediaStore.Video.Thumbnails.MINI_KIND, null,
                )
            } catch (e: Exception) {
                null
            } ?: return@execute
            thumbs.put(item.id, bmp)
            into.post { if (into.tag == item.id) into.setImageBitmap(bmp) }
        }
    }

    // ---------------------------------------------------------------- list

    private sealed class Row {
        data class Folder(val name: String, val count: Int) : Row()
        data class Video(val item: VideoItem) : Row()
    }

    private inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val icon: ImageView = v.findViewById(R.id.icon)
        val badge: TextView = v.findViewById(R.id.badge)
        val name: TextView = v.findViewById(R.id.name)
        val meta: TextView = v.findViewById(R.id.meta)
        val progress: ProgressBar = v.findViewById(R.id.progress)
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        private var rows: List<Row> = emptyList()

        fun submit(r: List<Row>) {
            rows = r
            notifyDataSetChanged()
        }

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_video, parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            when (val row = rows[position]) {
                is Row.Folder -> {
                    h.thumb.tag = null
                    h.thumb.setImageDrawable(null)
                    h.icon.visibility = View.VISIBLE
                    h.icon.setImageResource(R.drawable.ic_folder)
                    h.badge.visibility = View.GONE
                    h.name.text = row.name
                    h.meta.text = resources.getQuantityString(R.plurals.videos, row.count, row.count)
                    h.progress.visibility = View.GONE
                    h.itemView.setOnClickListener { showFolder(row.name) }
                }
                is Row.Video -> {
                    val v = row.item
                    h.icon.visibility = View.GONE
                    loadThumb(v, h.thumb)
                    h.badge.visibility = View.VISIBLE
                    h.badge.text = formatTime(v.durationMs / 1000.0)
                    h.name.text = v.name
                    h.meta.text = Formatter.formatShortFileSize(this@MainActivity, v.size)
                    val p = prefs.progress(v.uri)
                    h.progress.visibility = if (p > 0) View.VISIBLE else View.GONE
                    h.progress.progress = p
                    h.itemView.setOnClickListener { play(v.uri, v.name) }
                }
            }
        }
    }
}
