/*
 * TV (Leanback) IPTV settings: edit the M3U URL with the remote, toggle auto-start,
 * refresh the playlist and clear the cached M3U.
 */
package org.videolan.television.ui.preferences

import android.content.SharedPreferences
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.tools.Settings
import org.videolan.vlc.R
import org.videolan.vlc.iptv.IPTV_M3U_URL
import org.videolan.vlc.iptv.IptvActivity
import org.videolan.vlc.iptv.IptvManager
import org.videolan.vlc.iptv.IptvRefreshStatus

class PreferencesIptv : BasePreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener,
    CoroutineScope by MainScope() {

    override fun getXml() = R.xml.preferences_iptv

    override fun getTitleId() = R.string.iptv

    override fun onStart() {
        super.onStart()
        preferenceScreen.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onStop() {
        super.onStop()
        preferenceScreen.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        coroutineContext.cancel()
    }

    override fun onCreatePreferences(bundle: Bundle?, s: String?) {
        super.onCreatePreferences(bundle, s)
        updateSummaries()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        updateSummaries()
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        val dialog = buildPreferenceDialogFragment(preference)
        if (dialog is CustomEditTextPreferenceDialogFragment) {
            if (preference.key == IPTV_M3U_URL) {
                dialog.setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            }
            return
        }
        super.onDisplayPreferenceDialog(preference)
    }

    private fun updateSummaries() {
        val context = context ?: return
        val url = IptvManager.getUrl(context)
        findPreference<EditTextPreference>(IPTV_M3U_URL)?.summary =
                url.ifEmpty { getString(R.string.iptv_m3u_url_summary) }
        val channels = IptvManager.readChannels(context)
        val lastUpdate = IptvManager.getLastUpdateText(context)
        findPreference<Preference>("iptv_refresh")?.summary =
                if (channels.isEmpty() || lastUpdate == null) getString(R.string.iptv_cache_empty)
                else getString(R.string.iptv_cache_info, channels.size, lastUpdate)
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        val context = context ?: return super.onPreferenceTreeClick(preference)
        when (preference.key) {
            "iptv_launch" -> {
                if (!IptvManager.isConfigured(context)) {
                    Toast.makeText(context, R.string.iptv_url_required, Toast.LENGTH_LONG).show()
                } else {
                    IptvActivity.start(context)
                }
                return true
            }
            "iptv_refresh" -> {
                if (!IptvManager.isConfigured(context)) {
                    Toast.makeText(context, R.string.iptv_url_required, Toast.LENGTH_LONG).show()
                    return true
                }
                launch {
                    val result = withContext(Dispatchers.IO) { IptvManager.refresh(context) }
                    val channels = withContext(Dispatchers.IO) { IptvManager.readChannels(context) }
                    val message = when (result.status) {
                        IptvRefreshStatus.UPDATED -> getString(R.string.iptv_updated, channels.size)
                        IptvRefreshStatus.TIMEOUT -> getString(R.string.iptv_timeout_cache, channels.size)
                        IptvRefreshStatus.FAILED -> getString(R.string.iptv_failed_cache, channels.size)
                        IptvRefreshStatus.NOT_CONFIGURED -> getString(R.string.iptv_url_required)
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    updateSummaries()
                }
                return true
            }
            "iptv_clear_cache" -> {
                IptvManager.clearCache(context)
                Toast.makeText(context, R.string.iptv_cache_cleared, Toast.LENGTH_LONG).show()
                updateSummaries()
                return true
            }
        }
        return super.onPreferenceTreeClick(preference)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == IPTV_M3U_URL) view?.post { updateSummaries() }
    }
}
