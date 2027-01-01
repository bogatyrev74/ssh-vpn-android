package dev.sshvpn

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView

/** Status, connect button and log. The servers are entered in [ConfigActivity]. */
class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var config: Button
    private lateinit var log: TextView

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        store = Store(this)
        val box = column()
        status = box.label("", 24f)
        toggle = box.button("", ::onToggle)
        config = box.button("", ::openConfig)
        log = box.label("", 12f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        show(box)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
    }

    override fun onStart() {
        super.onStart()
        config.text = getString(R.string.config_button, store.load().size)
        VpnState.listener = ::render
        render()
    }

    override fun onStop() {
        VpnState.listener = null
        super.onStop()
    }

    private fun render() {
        status.setText(VpnState.status.label)
        toggle.setText(if (VpnState.status == Status.OFF) R.string.connect else R.string.disconnect)
        log.text = VpnState.logText()
    }

    private fun openConfig() = startActivity(Intent(this, ConfigActivity::class.java))

    private fun onToggle() {
        if (VpnState.status != Status.OFF) return SshVpnService.stop(this)
        if (store.load().isEmpty()) {
            toast(getString(R.string.no_servers))
            return openConfig()
        }
        val consent = VpnService.prepare(this)
        if (consent == null) SshVpnService.start(this) else startActivityForResult(consent, REQ_VPN)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        if (req == REQ_VPN && result == RESULT_OK) SshVpnService.start(this)
    }

    private companion object { const val REQ_VPN = 1 }
}
