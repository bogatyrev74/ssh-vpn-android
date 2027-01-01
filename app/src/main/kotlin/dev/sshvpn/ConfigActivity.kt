package dev.sshvpn

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import java.io.ByteArrayOutputStream

/** The user's own servers: entered in a form, as JSON text, or imported from a file. */
class ConfigActivity : Activity() {
    private lateinit var store: Store
    private lateinit var list: LinearLayout
    private var servers = emptyList<SshConfig>()
    private var openKeyField: EditText? = null

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        store = Store(this)
        val box = column()
        box.label(getString(R.string.config), 24f)
        box.label(getString(R.string.config_hint))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(list)
        box.button(getString(R.string.add_server)) { editServer(null) }
        box.button(getString(R.string.edit_text), ::editText)
        box.button(getString(R.string.import_config)) { pickFile(REQ_CONFIG) }
        show(box)
        servers = store.load()
        renderServers()
    }

    private fun renderServers() {
        list.removeAllViews()
        servers.forEachIndexed { i, s ->
            list.addView(Button(this).apply {
                text = "${s.user}@${s.host}:${s.port}"
                isAllCaps = false
                setOnClickListener { editServer(i) }
            })
        }
    }

    private fun update(new: List<SshConfig>) {
        servers = new
        store.save(new)
        renderServers()
    }

    /** Edits server [index], or adds a new one when it is null. */
    private fun editServer(index: Int?) {
        val old = index?.let { servers[it] }
        val box = column()
        val host = box.field(R.string.server, PLAIN or InputType.TYPE_TEXT_VARIATION_URI, old?.host)
        val port = box.field(R.string.port, InputType.TYPE_CLASS_NUMBER, (old?.port ?: 22).toString())
        val user = box.field(R.string.user, PLAIN, old?.user)
        val password = box.field(
            R.string.password, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, old?.password
        )
        val key = box.field(R.string.private_key, PLAIN or InputType.TYPE_TEXT_FLAG_MULTI_LINE, old?.privateKey)
        key.maxLines = 4
        key.textSize = 11f
        box.button(getString(R.string.key_from_file)) { pickFile(REQ_KEY) }
        if (old != null) box.button(getString(R.string.reset_host_key)) { resetHostKey(old) }
        openKeyField = key

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (old == null) R.string.new_server else R.string.server)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .apply {
                if (index != null) setNeutralButton(R.string.delete) { _, _ ->
                    update(servers.filterIndexed { i, _ -> i != index })
                }
            }
            .setOnDismissListener { openKeyField = null }
            .show()
        dialog.setCanceledOnTouchOutside(false) // a stray tap must not discard the input
        // Set here rather than in the builder, so an invalid form keeps the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val s = SshConfig(
                host.text.toString().trim(), port.text.toString().toIntOrNull() ?: 0, user.text.toString().trim(),
                password.text.toString(), key.text.toString().trim(),
            )
            val problem = s.problem()
            if (problem != null) return@setOnClickListener toast(describe(problem))
            update(if (index == null) servers + s else servers.mapIndexed { i, o -> if (i == index) s else o })
            dialog.dismiss()
        }
    }

    private fun editText() {
        val box = column()
        val text = box.field(
            R.string.config, PLAIN or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            Store.toJson(servers.ifEmpty { listOf(SshConfig("vpn.example.com", 22, "vpn", "", "")) }),
        )
        text.typeface = Typeface.MONOSPACE
        text.textSize = 12f
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.config)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .show()
        dialog.setCanceledOnTouchOutside(false)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val new = parse(text.text.toString()) ?: return@setOnClickListener
            update(new)
            dialog.dismiss()
        }
    }

    private fun parse(text: String): List<SshConfig>? = try {
        Store.parse(text)
    } catch (e: BadServerException) {
        toast(getString(R.string.config_error, getString(R.string.server_error, e.index, describe(e.problem))))
        null
    } catch (e: Exception) {
        toast(getString(R.string.config_error, e.message))
        null
    }

    private fun importConfig(text: String) {
        val new = parse(text) ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.import_config)
            .setMessage(getString(R.string.import_text, new.size, servers.size))
            .setPositiveButton(R.string.replace) { _, _ -> update(new) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun resetHostKey(s: SshConfig) {
        val saved = store.get(s.host, s.port) ?: getString(R.string.none)
        AlertDialog.Builder(this)
            .setTitle(R.string.reset_host_key)
            .setMessage(getString(R.string.reset_host_key_text, saved))
            .setPositiveButton(R.string.reset) { _, _ -> store.forgetHostKey(s.host, s.port) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun pickFile(request: Int) = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), request
    )

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        if (result != RESULT_OK) return
        val text = data?.data?.let(::readText) ?: return toast(getString(R.string.file_unreadable))
        when (req) {
            REQ_CONFIG -> importConfig(text)
            REQ_KEY -> if ("PRIVATE KEY" in text) openKeyField?.setText(text) else toast(getString(R.string.not_a_key))
        }
    }

    /** Reads at most 1 MB, in case a huge file is picked by mistake. */
    private fun readText(uri: Uri): String? = runCatching {
        contentResolver.openInputStream(uri)!!.use { s ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (out.size() < 1_000_000) {
                val n = s.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toString("UTF-8")
        }
    }.getOrNull()

    private companion object {
        const val REQ_KEY = 2
        const val REQ_CONFIG = 3
        const val PLAIN = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }
}
