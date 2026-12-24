/*
 * Full-screen IPTV player: refreshes the M3U (2s timeout, cached fallback) and plays the stream.
 * OK / DPAD_CENTER (TV remote) or a screen tap (phone) shows the channel list;
 * DPAD_UP / DPAD_DOWN switches channel +/-1 directly when the list is hidden (or navigates the list when visible);
 * DPAD_RIGHT / DPAD_LEFT adjusts volume up / down (TV system / HDMI-CEC compatible);
 * BACK closes the list or exits IPTV.
 */
package org.videolan.vlc.iptv

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import org.videolan.resources.AndroidDevices
import org.videolan.tools.Settings
import org.videolan.vlc.R

class IptvActivity : AppCompatActivity() {

    private var libVLC: LibVLC? = null
    private var player: MediaPlayer? = null
    private var channels: List<IptvChannel> = emptyList()
    private var currentIndex = -1
    private var loadJob: Job? = null
    private lateinit var overlay: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var nowPlayingView: TextView
    private lateinit var volumeHint: TextView
    private lateinit var channelList: RecyclerView
    private lateinit var adapter: ChannelAdapter
    private lateinit var audioManager: AudioManager

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, IptvActivity::class.java))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_iptv)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC
        hideSystemUi()

        val videoLayout = findViewById<VLCVideoLayout>(R.id.iptv_video)
        overlay = findViewById(R.id.iptv_overlay)
        statusView = findViewById(R.id.iptv_status)
        nowPlayingView = findViewById(R.id.iptv_now_playing)
        volumeHint = findViewById(R.id.iptv_volume_hint)
        channelList = findViewById(R.id.iptv_channels)
        adapter = ChannelAdapter { index ->
            playChannel(index)
            hideOverlay()
        }
        channelList.layoutManager = LinearLayoutManager(this)
        channelList.adapter = adapter
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        videoLayout.isClickable = true
        videoLayout.setOnClickListener { toggleOverlay() }

        try {
            libVLC = LibVLC(this, arrayListOf("--no-video-title-show", "--network-caching=1000"))
            player = MediaPlayer(libVLC).apply {
                attachViews(videoLayout, null, false, false)
                setEventListener(MediaPlayer.EventListener { event ->
                    if (event.type == MediaPlayer.Event.EncounteredError) {
                        lifecycleScope.launch {
                            statusView.text = getString(R.string.iptv_no_playlist)
                            Toast.makeText(this@IptvActivity, R.string.iptv_no_playlist, Toast.LENGTH_LONG).show()
                        }
                    }
                })
            }
        } catch (e: Exception) {
            android.util.Log.e("VLC/IptvActivity", "Unable to initialize LibVLC", e)
        }

        onBackPressedDispatcher.addCallback(this, true) {
            if (overlay.visibility == View.VISIBLE) hideOverlay() else exitIptv()
        }

        loadPlaylist()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    /**
     * TV remote shortcuts:
     * - OK / DPAD_CENTER: show the channel list (when hidden)
     * - DPAD_UP / DPAD_DOWN: switch channel +/-1 without opening the list; navigate the list when visible
     * - DPAD_LEFT / DPAD_RIGHT: volume down / up
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                adjustVolume(false)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                adjustVolume(true)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isOverlayVisible()) super.onKeyDown(keyCode, event)
                else {
                    switchChannel(-1)
                    true
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isOverlayVisible()) super.onKeyDown(keyCode, event)
                else {
                    switchChannel(1)
                    true
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (isOverlayVisible()) super.onKeyDown(keyCode, event)
                else {
                    showOverlay()
                    true
                }
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private val hideVolumeHint = Runnable { volumeHint.visibility = View.GONE }

    /**
     * TV remotes control TV / HDMI-CEC volume through system volume key events, not just the
     * local Android stream. Dispatch synthetic volume keys on TV so LEFT/RIGHT behave like the
     * remote's real volume buttons, and show our own hint instead of the system volume dialog
     * (which can steal D-pad focus on Android TV). Phones use the standard system volume UI.
     */
    private fun adjustVolume(raise: Boolean) {
        val direction = if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        if (AndroidDevices.isAndroidTv) {
            val keyCode = if (raise) KeyEvent.KEYCODE_VOLUME_UP else KeyEvent.KEYCODE_VOLUME_DOWN
            val before = safeStreamVolume()
            val now = SystemClock.uptimeMillis()
            try {
                window.decorView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                window.decorView.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            } catch (e: Exception) {
                android.util.Log.w("VLC/IptvActivity", "Unable to dispatch TV volume key", e)
            }
            if (safeStreamVolume() == before && !audioManager.isVolumeFixed) {
                try {
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
                } catch (e: Exception) {
                    android.util.Log.w("VLC/IptvActivity", "Unable to adjust volume", e)
                }
            }
            volumeHint.text = getString(if (raise) R.string.iptv_volume_up else R.string.iptv_volume_down)
            volumeHint.visibility = View.VISIBLE
            volumeHint.removeCallbacks(hideVolumeHint)
            volumeHint.postDelayed(hideVolumeHint, 1200)
        } else {
            try {
                audioManager.adjustVolume(direction, AudioManager.FLAG_SHOW_UI)
            } catch (e: Exception) {
                android.util.Log.w("VLC/IptvActivity", "Unable to adjust volume", e)
            }
        }
    }

    private fun safeStreamVolume(): Int = try {
        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
    } catch (_: Exception) {
        -1
    }

    private fun switchChannel(delta: Int) {
        if (channels.isEmpty()) return
        val base = if (currentIndex in channels.indices) currentIndex else 0
        playChannel((base + delta + channels.size) % channels.size)
    }

    private fun isOverlayVisible() = overlay.visibility == View.VISIBLE

    private fun toggleOverlay() {
        if (isOverlayVisible()) hideOverlay() else showOverlay()
    }

    private fun showOverlay() {
        overlay.visibility = View.VISIBLE
        hideSystemUi()
        val pos = if (currentIndex in channels.indices) currentIndex else 0
        channelList.scrollToPosition(pos)
        channelList.post {
            val focused = channelList.findViewHolderForAdapterPosition(pos)?.itemView
            (focused ?: channelList).requestFocus()
        }
    }

    private fun hideOverlay() {
        overlay.visibility = View.GONE
        hideSystemUi()
    }

    private fun loadPlaylist() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            statusView.text = getString(R.string.iptv_updating)
            val result = withContext(Dispatchers.IO) { IptvManager.refresh(this@IptvActivity) }
            val list = withContext(Dispatchers.IO) { IptvManager.readChannels(this@IptvActivity) }
            channels = list
            adapter.submit(list)

            statusView.text = when (result.status) {
                IptvRefreshStatus.UPDATED -> getString(R.string.iptv_updated, list.size)
                IptvRefreshStatus.TIMEOUT -> getString(R.string.iptv_timeout_cache, list.size)
                IptvRefreshStatus.FAILED -> getString(R.string.iptv_failed_cache, list.size)
                IptvRefreshStatus.NOT_CONFIGURED -> getString(R.string.iptv_url_required)
            }
            if (list.isEmpty()) {
                nowPlayingView.text = getString(R.string.iptv_no_playlist)
                showOverlay()
            } else {
                val savedUrl = Settings.getInstance(this@IptvActivity).getString("iptv_last_channel", "")
                val startIndex = list.indexOfFirst { it.url == savedUrl }.let { if (it >= 0) it else 0 }
                playChannel(startIndex)
            }
        }
    }

    private fun playChannel(index: Int) {
        val mediaPlayer = player ?: return
        val libvlc = libVLC ?: return
        if (index !in channels.indices) return
        currentIndex = index
        val channel = channels[index]
        nowPlayingView.text = getString(R.string.iptv_now_playing, channel.name)
        adapter.setSelected(index)
        Settings.getInstance(this).edit { putString("iptv_last_channel", channel.url) }
        try {
            mediaPlayer.stop()
            val media = Media(libvlc, Uri.parse(channel.url))
            media.addOption(":network-caching=1000")
            mediaPlayer.play(media)
            media.release()
        } catch (e: Exception) {
            android.util.Log.e("VLC/IptvActivity", "Unable to play channel: ${channel.url}", e)
        }
    }

    private fun releasePlayer() {
        loadJob?.cancel()
        try {
            player?.stop()
            player?.detachViews()
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        try {
            libVLC?.release()
        } catch (_: Exception) {
        }
        libVLC = null
    }

    private fun exitIptv() {
        releasePlayer()
        // Return to whichever VLC interface opened IPTV (normal or Android TV mode).
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        releasePlayer()
    }

    private inner class ChannelAdapter(private val onClick: (Int) -> Unit)
        : RecyclerView.Adapter<ChannelAdapter.ViewHolder>() {

        private var items: List<IptvChannel> = emptyList()
        private var selected = -1

        fun submit(list: List<IptvChannel>) {
            items = list
            notifyDataSetChanged()
        }

        fun setSelected(index: Int) {
            val previous = selected
            selected = index
            if (previous in items.indices) notifyItemChanged(previous)
            if (selected in items.indices) notifyItemChanged(selected)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.iptv_channel_item, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val channel = items[position]
            holder.name.text = channel.name
            holder.group.text = channel.group
            holder.itemView.isFocusable = true
            holder.itemView.isClickable = true
            holder.itemView.setOnClickListener { onClick(position) }
            updateColors(holder, position)
        }

        private fun updateColors(holder: ViewHolder, position: Int) {
            val active = position == selected
            holder.name.setTextColor(if (active) Color.YELLOW else Color.parseColor("#B0B0B0"))
            holder.group.setTextColor(if (active) Color.parseColor("#FFE082") else Color.parseColor("#707070"))
        }

        override fun getItemCount() = items.size

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.iptv_channel_name)
            val group: TextView = view.findViewById(R.id.iptv_channel_group)
        }
    }
}
