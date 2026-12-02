package org.sipdroid.sipua

import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Grouped PenguinOS settings: accounts, audio, network and notifications. */
class SipSettingsActivity : android.app.Activity(), SipCallController.Listener {

    private lateinit var accountStatus: TextView
    private lateinit var transportValue: TextView
    private lateinit var statusSwitch: Switch
    private lateinit var autoRecordSwitch: Switch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sip_settings)
        SipCallController.initialize(this)
        accountStatus = findViewById(R.id.account_status)
        transportValue = findViewById(R.id.transport_value)
        statusSwitch = findViewById(R.id.switch_status_notification)
        autoRecordSwitch = findViewById(R.id.switch_auto_record)
        findViewById<TextView>(R.id.version_value).text = BuildConfig.VERSION_NAME

        findViewById<ImageButton>(R.id.back_button).setOnClickListener { finish() }
        findViewById<View>(R.id.add_account).setOnClickListener { showAccountDialog() }
        findViewById<View>(R.id.account_row).setOnClickListener { showAccountDialog() }
        findViewById<View>(R.id.reregister_row).setOnClickListener {
            if (!SipCallController.register(this)) {
                Toast.makeText(this, "Add an account first", Toast.LENGTH_SHORT).show()
            }
        }
        statusSwitch.isChecked = SipCallController.statusNotificationsEnabled(this)
        statusSwitch.setOnCheckedChangeListener { _, checked ->
            SipCallController.setStatusNotificationsEnabled(this, checked)
        }
        autoRecordSwitch.isChecked = SipCallController.autoRecordEnabled(this)
        autoRecordSwitch.setOnCheckedChangeListener { _, checked ->
            SipCallController.setAutoRecordEnabled(this, checked)
        }
        render()
    }

    override fun onStart() {
        super.onStart()
        SipCallController.addListener(this)
        render()
    }

    override fun onStop() {
        SipCallController.removeListener(this)
        super.onStop()
    }

    private fun render() {
        val account = SipCallController.loadAccount(this)
        // Never show raw credentials on a top-level screen.
        accountStatus.text = when {
            SipCallController.isRegistered() -> "Connected"
            account != null -> "Configured"
            else -> "Not configured"
        }
        transportValue.text = (account?.transport ?: "udp").uppercase()
    }

    private fun showAccountDialog() {
        val account = SipCallController.loadAccount(this)
        val padding = (16 * resources.displayMetrics.density).toInt()
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        val server = editText("Server", account?.server, InputType.TYPE_CLASS_TEXT)
        val username = editText("Username", account?.username, InputType.TYPE_CLASS_TEXT)
        val password = editText(
            "Password",
            account?.password,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        val port = editText(
            "Port",
            (account?.port ?: 5060).toString(),
            InputType.TYPE_CLASS_NUMBER,
        )
        val tcp = Switch(this).apply {
            text = "Use TCP"
            isChecked = account?.transport.equals("tcp", ignoreCase = true)
        }
        fields.addView(server)
        fields.addView(username)
        fields.addView(password)
        fields.addView(port)
        fields.addView(tcp)

        AlertDialog.Builder(this)
            .setTitle(R.string.settings_account)
            .setView(fields)
            .setPositiveButton("Save") { _, _ ->
                val host = server.text.toString().trim()
                val user = username.text.toString().trim()
                if (host.isEmpty() || user.isEmpty()) {
                    Toast.makeText(this, "Server and username are required", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val portNumber = port.text.toString().trim().toIntOrNull() ?: 5060
                SipCallController.configure(
                    this,
                    user,
                    password.text.toString(),
                    host,
                    portNumber,
                    if (tcp.isChecked) "tcp" else "udp",
                )
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun editText(hint: String, value: String?, inputType: Int): EditText =
        EditText(this).apply {
            this.hint = hint
            this.inputType = inputType
            setText(value ?: "")
            setSingleLine(true)
        }

    override fun onRegistrationState(registered: Boolean, reason: String) {
        runOnUiThread { render() }
    }

    override fun onCallState(state: Int, remoteUri: String, displayName: String, detail: String) {
    }

    override fun onMediaActive(active: Boolean, sampleRate: Int) {
    }
}
