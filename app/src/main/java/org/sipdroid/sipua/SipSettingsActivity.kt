package org.sipdroid.sipua

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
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
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Grouped PenguinOS settings: accounts, codecs, audio, network, notifications and backups. */
class SipSettingsActivity : android.app.Activity(), SipCallController.Listener, SipAppUpdater.Listener {

    companion object {
        private const val REQ_EXPORT_BACKUP = 2001
        private const val REQ_IMPORT_BACKUP = 2002
        private const val REQ_NOTIFICATIONS = 2003
        private const val MAX_BACKUP_BYTES = 512 * 1024
    }

    private lateinit var accountsContainer: LinearLayout
    private lateinit var materialExpressiveSwitch: Switch
    private lateinit var codecsValue: TextView
    private lateinit var audioEffectsSwitch: Switch
    private lateinit var autoRecordSwitch: Switch
    private lateinit var transportValue: TextView
    private lateinit var updateStatusValue: TextView
    private lateinit var autoUpdateSwitch: Switch
    private lateinit var statusSwitch: Switch
    private lateinit var statusNotificationHint: TextView
    private lateinit var stunSwitch: Switch
    private lateinit var balanceDisplaySwitch: Switch
    private lateinit var appLogsSwitch: Switch
    private lateinit var debugLogStatus: TextView
    private lateinit var fullScreenStatus: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var notificationsStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        SipThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sip_settings)
        SipCallController.initialize(this)
        accountsContainer = findViewById(R.id.accounts_list_container)
        materialExpressiveSwitch = findViewById(R.id.switch_material_expressive)
        codecsValue = findViewById(R.id.codecs_value)
        audioEffectsSwitch = findViewById(R.id.switch_audio_effects)
        autoRecordSwitch = findViewById(R.id.switch_auto_record)
        transportValue = findViewById(R.id.transport_value)
        updateStatusValue = findViewById(R.id.update_status_value)
        autoUpdateSwitch = findViewById(R.id.switch_auto_update)
        statusSwitch = findViewById(R.id.switch_status_notification)
        statusNotificationHint = findViewById(R.id.status_notification_hint)
        stunSwitch = findViewById(R.id.switch_stun)
        balanceDisplaySwitch = findViewById(R.id.switch_balance_display)
        appLogsSwitch = findViewById(R.id.switch_app_logs)
        debugLogStatus = findViewById(R.id.debug_log_status)
        fullScreenStatus = findViewById(R.id.full_screen_intent_status)
        batteryStatus = findViewById(R.id.battery_optimization_status)
        notificationsStatus = findViewById(R.id.notifications_status)
        findViewById<TextView>(R.id.version_value).text = "v${BuildConfig.VERSION_NAME}"

        findViewById<ImageButton>(R.id.back_button).setOnClickListener { finish() }
        materialExpressiveSwitch.isChecked = SipThemeManager.isExpressiveEnabled(this)
        materialExpressiveSwitch.setOnCheckedChangeListener { _, checked ->
            if (SipThemeManager.isExpressiveEnabled(this) != checked) {
                SipThemeManager.setExpressiveEnabled(this, checked)
                recreate()
                @Suppress("DEPRECATION")
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            }
        }
        findViewById<View>(R.id.material_expressive_row).setOnClickListener {
            materialExpressiveSwitch.toggle()
        }
        findViewById<View>(R.id.add_account).setOnClickListener { showAccountDialog(null) }
        findViewById<View>(R.id.codecs_row).setOnClickListener { showCodecDialog() }
        findViewById<View>(R.id.reregister_row).setOnClickListener {
            if (blockedByActiveCall()) return@setOnClickListener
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
            updateStatusNotificationHint()
        }

        stunSwitch.isChecked = SipCallController.stunEnabled(this)
        stunSwitch.setOnCheckedChangeListener { _, checked ->
            SipCallController.setStunEnabled(this, checked)
            if (SipCallController.isConfigured()) {
                SipCallController.register(this)
            }
        }
        findViewById<View>(R.id.transport_row).setOnClickListener {
            showTransportSelector()
        }

        balanceDisplaySwitch.isChecked = AmarIpBalanceClient.isEnabled(this)
        balanceDisplaySwitch.setOnCheckedChangeListener { _, checked ->
            AmarIpBalanceClient.setEnabled(this, checked)
        }

        appLogsSwitch.isChecked = SipAppLogs.isEnabled(this)
        appLogsSwitch.setOnCheckedChangeListener { _, checked ->
            SipAppLogs.setEnabled(this, checked)
            updateDeviceStatus()
        }
        findViewById<View>(R.id.share_logs_row).setOnClickListener { SipAppLogs.share(this) }
        findViewById<View>(R.id.clear_logs_row).setOnClickListener {
            SipAppLogs.clear(this)
            updateDeviceStatus()
        }
        findViewById<View>(R.id.full_screen_intent_row).setOnClickListener {
            openFullScreenIntentSettings()
        }
        findViewById<View>(R.id.battery_optimization_row).setOnClickListener {
            openBatteryOptimizationSettings()
        }
        findViewById<View>(R.id.notifications_row).setOnClickListener {
            openNotificationSettings()
        }

        findViewById<View>(R.id.check_update_row).setOnClickListener {
            val st = SipAppUpdater.currentState()
            val apk = st.apkFile
            if (st.status == SipAppUpdater.Status.READY && apk != null && apk.exists()) {
                SipAppUpdater.installApk(this, apk)
            } else {
                SipAppUpdater.checkAndAutoDownload(this, force = true)
            }
        }
        autoUpdateSwitch.isChecked = SipAppUpdater.autoDownloadEnabled(this)
        autoUpdateSwitch.setOnCheckedChangeListener { _, checked ->
            SipAppUpdater.setAutoDownloadEnabled(this, checked)
        }

        findViewById<View>(R.id.export_backup_row).setOnClickListener { confirmExportBackup() }
        findViewById<View>(R.id.import_backup_row).setOnClickListener { launchImportBackup() }
        render()
    }

    override fun onStart() {
        super.onStart()
        SipCallController.addListener(this)
        SipAppUpdater.addListener(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        SipAppUpdater.resumePendingInstall(this)
        updateDeviceStatus()
    }

    override fun onStop() {
        SipAppUpdater.removeListener(this)
        SipCallController.removeListener(this)
        super.onStop()
    }

    override fun onUpdateState(state: SipAppUpdater.UpdateState) {
        if (isFinishing || isDestroyed) return
        updateStatusValue.text = when (state.status) {
            SipAppUpdater.Status.IDLE -> if (state.message.isNotEmpty()) state.message else "Tap to check"
            SipAppUpdater.Status.CHECKING -> "Checking..."
            SipAppUpdater.Status.UP_TO_DATE -> "Up to date"
            SipAppUpdater.Status.DOWNLOADING -> "Downloading ${state.progressPct}%"
            SipAppUpdater.Status.READY -> "Tap to install ${state.latestTag}"
            SipAppUpdater.Status.ERROR -> state.message.ifEmpty { "Check failed" }
        }
        val colorAttr = when (state.status) {
            SipAppUpdater.Status.READY -> R.attr.sipCallAccent
            SipAppUpdater.Status.DOWNLOADING -> R.attr.sipPrimary
            SipAppUpdater.Status.ERROR -> R.attr.sipError
            else -> R.attr.sipTextSecondary
        }
        updateStatusValue.setTextColor(SipThemeManager.resolveColor(this, colorAttr))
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
        balanceDisplaySwitch.isChecked = AmarIpBalanceClient.isEnabled(this)
        updateStatusNotificationHint()
        updateDeviceStatus()
    }

    private fun updateStatusNotificationHint() {
        val hasAccount = SipCallController.loadAccount(this) != null
        val enabled = SipCallController.statusNotificationsEnabled(this)
        val warn = !enabled && hasAccount
        statusNotificationHint.text = if (warn) {
            "Off — incoming calls may be missed in background"
        } else {
            "Keep running in background to receive incoming calls"
        }
        statusNotificationHint.setTextColor(
            SipThemeManager.resolveColor(
                this,
                if (warn) R.attr.sipError else R.attr.sipTextSecondary,
            ),
        )
    }

    private fun showTransportSelector() {
        val account = SipCallController.loadAccount(this) ?: run {
            Toast.makeText(this, "Add an account first", Toast.LENGTH_SHORT).show()
            return
        }
        val current = if (account.transport.equals("tcp", ignoreCase = true)) 1 else 0
        AlertDialog.Builder(this)
            .setTitle("Transport")
            .setSingleChoiceItems(arrayOf("UDP", "TCP"), current) { dialog, which ->
                dialog.dismiss()
                val next = if (which == 1) "tcp" else "udp"
                if (!next.equals(account.transport, ignoreCase = true)) {
                    if (blockedByActiveCall()) return@setSingleChoiceItems
                    SipCallController.saveAccount(
                        this,
                        account.id,
                        account.label,
                        account.username,
                        account.password,
                        account.server,
                        account.port,
                        next,
                    )
                    Toast.makeText(this, "Transport set to ${next.uppercase()}", Toast.LENGTH_SHORT)
                        .show()
                    render()
                }
            }
            .show()
    }

    /** Full-screen intent, battery exemption and debug-capture status. */
    private fun updateDeviceStatus() {
        val notifications = getSystemService(NotificationManager::class.java)
        val fullScreenAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            notifications?.canUseFullScreenIntent() == true
        fullScreenStatus.text = if (fullScreenAllowed) {
            "Allowed"
        } else {
            "Not allowed · tap to enable"
        }
        fullScreenStatus.setTextColor(
            SipThemeManager.resolveColor(
                this,
                if (fullScreenAllowed) R.attr.sipCallAccent else R.attr.sipError,
            ),
        )

        val power = getSystemService(PowerManager::class.java)
        val exempt = power?.isIgnoringBatteryOptimizations(packageName) == true
        batteryStatus.text = if (exempt) {
            "Unrestricted"
        } else {
            "Optimized · tap to disable"
        }
        batteryStatus.setTextColor(
            SipThemeManager.resolveColor(
                this,
                if (exempt) R.attr.sipCallAccent else R.attr.sipTextSecondary,
            ),
        )

        val notificationsOn = notifications?.areNotificationsEnabled() == true &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED)
        notificationsStatus.text = if (notificationsOn) {
            "Enabled"
        } else {
            "Disabled · tap to enable"
        }
        notificationsStatus.setTextColor(
            SipThemeManager.resolveColor(
                this,
                if (notificationsOn) R.attr.sipCallAccent else R.attr.sipError,
            ),
        )

        if (appLogsSwitch.isChecked != SipAppLogs.isEnabled(this)) {
            appLogsSwitch.isChecked = SipAppLogs.isEnabled(this)
        }
        val file = SipAppLogs.logFile(this)
        val sizeKb = file.length() / 1024
        debugLogStatus.text = when {
            SipAppLogs.isEnabled(this) && sizeKb > 0 ->
                "Recording · ${sizeKb} KB · tap to share"
            SipAppLogs.isEnabled(this) -> "Recording · tap to share"
            sizeKb > 0 -> "Stopped · ${sizeKb} KB · tap to share"
            else -> "Off"
        }
    }

    private fun openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Toast.makeText(
                this,
                "Full-screen incoming calls are allowed on this Android version",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:$packageName"),
                ),
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS))
        }
    }

    private fun openBatteryOptimizationSettings() {
        val power = getSystemService(PowerManager::class.java)
        if (power?.isIgnoringBatteryOptimizations(packageName) == true) {
            Toast.makeText(this, "Battery optimization is already disabled", Toast.LENGTH_SHORT)
                .show()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ),
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS))
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) updateDeviceStatus()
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
                setTextColor(SipThemeManager.resolveColor(this@SipSettingsActivity, R.attr.sipTextSecondary))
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
                        setBackgroundColor(SipThemeManager.resolveColor(this@SipSettingsActivity, R.attr.sipDivider))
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
                    SipThemeManager.resolveColor(
                        this@SipSettingsActivity,
                        if (isActive) R.attr.sipTextPrimary else R.attr.sipTextSecondary,
                    ),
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
                setTextColor(SipThemeManager.resolveColor(this@SipSettingsActivity, R.attr.sipTextPrimary))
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
                setTextColor(SipThemeManager.resolveColor(this@SipSettingsActivity, R.attr.sipPrimary))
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
                    if (blockedByActiveCall()) return@setOnClickListener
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
            return "Tap to switch" to SipThemeManager.resolveColor(this, R.attr.sipTextMuted)
        }
        val reason = SipCallController.registrationReason().trim()
        return when {
            SipCallController.isRegistered() ->
                "Connected" to SipThemeManager.resolveColor(this, R.attr.sipCallAccent)
            reason.equals("Connecting...", ignoreCase = true) ||
                reason.equals("Registering", ignoreCase = true) ->
                "Connecting..." to SipThemeManager.resolveColor(this, R.attr.sipPrimary)
            reason.isNotEmpty() ->
                "Failed · $reason" to SipThemeManager.resolveColor(this, R.attr.sipError)
            else ->
                "Configured" to SipThemeManager.resolveColor(this, R.attr.sipTextSecondary)
        }
    }

    private fun showCodecDialog() {
        val values = arrayOf("auto", "pcmu_first", "pcma_only", "pcmu_only")
        val labels = arrayOf(
            "Automatic (Recommended)",
            "Prefer US / Japan format",
            "International / Asia only (PCMA)",
            "US / Japan only (PCMU)",
        )
        val current = SipCallController.codecPreference(this)
        val selectedIndex = values.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Call audio format")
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
                if (blockedByActiveCall()) return@setPositiveButton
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
                if (blockedByActiveCall()) return@setNeutralButton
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

    private fun isCallActive(): Boolean =
        SipCallController.currentCallState() != SipCallController.STATE_IDLE

    /** True (and shows a Toast) when the action must wait for the call to end. */
    private fun blockedByActiveCall(): Boolean {
        if (!isCallActive()) return false
        Toast.makeText(this, "End the current call first", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun confirmExportBackup() {
        AlertDialog.Builder(this)
            .setTitle("Export backup?")
            .setMessage("The backup file contains your SIP account passwords in plain JSON. Keep it private.")
            .setPositiveButton("Export") { _, _ ->
                val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, "sipdroid-backup-$stamp.json")
                }
                startActivityForResult(intent, REQ_EXPORT_BACKUP)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchImportBackup() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain"))
        }
        startActivityForResult(intent, REQ_IMPORT_BACKUP)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_BACKUP -> {
                try {
                    val json = SipCallController.exportBackupJson(this)
                    val out = contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Unable to open output stream")
                    out.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    Toast.makeText(this, "Backup exported", Toast.LENGTH_SHORT).show()
                } catch (error: Exception) {
                    Toast.makeText(
                        this,
                        "Export failed: ${error.message ?: "error"}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            REQ_IMPORT_BACKUP -> {
                if (blockedByActiveCall()) return
                try {
                    val input = contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Unable to read selected file")
                    val text = input.use { stream ->
                        val buffer = ByteArray(4096)
                        val out = ByteArrayOutputStream()
                        var total = 0
                        while (true) {
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_BACKUP_BYTES) {
                                throw IllegalArgumentException("Backup file is too large")
                            }
                            out.write(buffer, 0, read)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                    val result = SipCallController.importBackupJson(this, text)
                    audioEffectsSwitch.isChecked = SipCallController.audioEffectsEnabled(this)
                    autoRecordSwitch.isChecked = SipCallController.autoRecordEnabled(this)
                    statusSwitch.isChecked = SipCallController.statusNotificationsEnabled(this)
                    stunSwitch.isChecked = SipCallController.stunEnabled(this)
                    autoUpdateSwitch.isChecked = SipAppUpdater.autoDownloadEnabled(this)
                    render()
                    Toast.makeText(
                        this,
                        "Imported ${result.importedAccounts} account(s) & settings",
                        Toast.LENGTH_SHORT,
                    ).show()
                } catch (error: Exception) {
                    Toast.makeText(
                        this,
                        "Import failed: ${error.message ?: "invalid backup"}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    override fun onRegistrationState(registered: Boolean, reason: String) {
        runOnUiThread { render() }
    }

    override fun onCallState(state: Int, remoteUri: String, displayName: String, detail: String) {
    }

    override fun onMediaActive(active: Boolean, sampleRate: Int) {
    }
}
