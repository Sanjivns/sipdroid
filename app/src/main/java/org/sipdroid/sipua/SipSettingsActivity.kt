package org.sipdroid.sipua

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Grouped PenguinOS settings: accounts, codecs, audio, network and notifications. */
class SipSettingsActivity : android.app.Activity(), SipCallController.Listener {

    private lateinit var accountsContainer: LinearLayout
    private lateinit var codecsValue: TextView
    private lateinit var audioEffectsSwitch: Switch
    private lateinit var autoRecordSwitch: Switch
    private lateinit var transportValue: TextView
    private lateinit var statusSwitch: Switch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sip_settings)
        SipCallController.initialize(this)
        accountsContainer = findViewById(R.id.accounts_list_container)
        codecsValue = findViewById(R.id.codecs_value)
        audioEffectsSwitch = findViewById(R.id.switch_audio_effects)
        autoRecordSwitch = findViewById(R.id.switch_auto_record)
        transportValue = findViewById(R.id.transport_value)
        statusSwitch = findViewById(R.id.switch_status_notification)
        findViewById<TextView>(R.id.version_value).text = BuildConfig.VERSION_NAME

        findViewById<ImageButton>(R.id.back_button).setOnClickListener { finish() }
        findViewById<View>(R.id.add_account).setOnClickListener { showAccountDialog(null) }
        findViewById<View>(R.id.codecs_row).setOnClickListener { showCodecDialog() }
        findViewById<View>(R.id.reregister_row).setOnClickListener {
            if (!SipCallController.register(this)) {
                Toast.makeText(this, "Add an account first", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Re-registering...", Toast.LENGTH_SHORT).show()
                render()
            }
        }

        audioEffectsSwitch.isChecked = SipCallController.audioEffectsEnabled(this)
        audioEffectsSwitch.setOnCheckedChangeListener { _, checked ->
            SipCallController.setAudioEffectsEnabled(this, checked)
        }

        autoRecordSwitch.isChecked = SipCallController.autoRecordEnabled(this)
        autoRecordSwitch.setOnCheckedChangeListener { _, checked ->
            SipCallController.setAutoRecordEnabled(this, checked)
        }

        statusSwitch.isChecked = SipCallController.statusNotificationsEnabled(this)
        statusSwitch.setOnCheckedChangeListener { _, checked ->
            SipCallController.setStatusNotificationsEnabled(this, checked)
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
        val accounts = SipCallController.listAccounts(this)
        val activeId = SipCallController.activeAccountId(this)
        val activeAccount = accounts.firstOrNull { it.id == activeId } ?: accounts.firstOrNull()

        renderAccounts(accounts, activeAccount?.id)
        codecsValue.text = SipCallController.codecPreferenceLabel(
            SipCallController.codecPreference(this),
        )
        transportValue.text = (activeAccount?.transport ?: "udp").uppercase()
    }

    private fun renderAccounts(
        accounts: List<SipCallController.SavedAccount>,
        activeId: String?,
    ) {
        accountsContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val vPad = (14 * density).toInt()

        if (accounts.isEmpty()) {
            val empty = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                setPadding(0, vPad, 0, vPad)
                text = "Not configured"
                setTextColor(getColor(R.color.text_secondary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            }
            accountsContainer.addView(empty)
            return
        }

        accounts.forEachIndexed { index, account ->
            if (index > 0) {
                accountsContainer.addView(
                    View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            density.toInt().coerceAtLeast(1),
                        )
                        setBackgroundColor(getColor(R.color.divider_line))
                    },
                )
            }
            val isActive = account.id == activeId
            val row = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, vPad, 0, vPad)
                val bgAttr = TypedValue()
                if (theme.resolveAttribute(android.R.attr.selectableItemBackground, bgAttr, true)) {
                    setBackgroundResource(bgAttr.resourceId)
                }
            }

            val icon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (22 * density).toInt(),
                    (22 * density).toInt(),
                ).apply { rightMargin = (12 * density).toInt() }
                setImageResource(R.drawable.ic_pref_account)
                imageTintList = ColorStateList.valueOf(
                    getColor(if (isActive) R.color.text_primary else R.color.text_secondary),
                )
            }

            val textCol = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
                orientation = LinearLayout.VERTICAL
            }

            // Never expose raw username@server on the top-level Settings screen.
            val title = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                text = account.label.ifBlank { "SIP Account ${index + 1}" }
                setTextColor(getColor(R.color.text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            }

            val (statusLabel, statusColor) = accountStatusText(isActive)
            val subtitle = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (3 * density).toInt() }
                text = statusLabel
                setTextColor(statusColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }

            textCol.addView(title)
            textCol.addView(subtitle)

            val editLink = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = (12 * density).toInt() }
                setPadding((8 * density).toInt(), (6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt())
                text = "Edit"
                setTextColor(getColor(R.color.accent_blue))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setOnClickListener { showAccountDialog(account) }
            }

            row.addView(icon)
            row.addView(textCol)
            row.addView(editLink)
            row.setOnClickListener {
                if (isActive) {
                    showAccountDialog(account)
                } else {
                    SipCallController.selectAccount(this, account.id)
                    Toast.makeText(this, "Switching account...", Toast.LENGTH_SHORT).show()
                    render()
                }
            }
            accountsContainer.addView(row)
        }
    }

    private fun accountStatusText(isActive: Boolean): Pair<String, Int> {
        if (!isActive) {
            return "Tap to switch" to getColor(R.color.text_muted)
        }
        val reason = SipCallController.registrationReason().trim()
        return when {
            SipCallController.isRegistered() ->
                "Connected" to getColor(R.color.accent_call)
            reason.equals("Connecting...", ignoreCase = true) ||
                reason.equals("Registering", ignoreCase = true) ->
                "Connecting..." to getColor(R.color.accent_blue)
            reason.isNotEmpty() ->
                "Failed · $reason" to getColor(R.color.danger)
            else ->
                "Configured" to getColor(R.color.text_secondary)
        }
    }

    private fun showCodecDialog() {
        val values = arrayOf("auto", "pcmu_first", "pcma_only", "pcmu_only")
        val labels = arrayOf(
            "PCMA / PCMU (Default)",
            "PCMU / PCMA",
            "PCMA only (A-law)",
            "PCMU only (u-law)",
        )
        val current = SipCallController.codecPreference(this)
        val selectedIndex = values.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Audio codecs")
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                SipCallController.setCodecPreference(this, values[which])
                render()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAccountDialog(account: SipCallController.SavedAccount?) {
        val padding = (16 * resources.displayMetrics.density).toInt()
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        val label = editText("Label (optional, e.g. Work)", account?.label, InputType.TYPE_CLASS_TEXT)
        val server = editText("Server / IP", account?.server, InputType.TYPE_CLASS_TEXT)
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
        fields.addView(label)
        fields.addView(server)
        fields.addView(username)
        fields.addView(password)
        fields.addView(port)
        fields.addView(tcp)

        val builder = AlertDialog.Builder(this)
            .setTitle(if (account == null) "Add account" else getString(R.string.settings_account))
            .setView(fields)
            .setPositiveButton("Save") { _, _ ->
                val host = server.text.toString().trim()
                val user = username.text.toString().trim()
                if (user.isEmpty() || (host.isEmpty() && !user.contains('@'))) {
                    Toast.makeText(this, "Server and username are required", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val portNumber = port.text.toString().trim().toIntOrNull() ?: 5060
                SipCallController.saveAccount(
                    context = this,
                    id = account?.id,
                    label = label.text.toString(),
                    username = user,
                    password = password.text.toString(),
                    server = host,
                    port = portNumber,
                    transport = if (tcp.isChecked) "tcp" else "udp",
                    activate = true,
                )
                render()
            }
            .setNegativeButton("Cancel", null)

        if (account != null) {
            builder.setNeutralButton("Delete") { _, _ ->
                SipCallController.deleteAccount(this, account.id)
                render()
            }
        }
        builder.show()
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
