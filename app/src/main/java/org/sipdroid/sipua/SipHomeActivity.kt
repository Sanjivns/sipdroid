package org.sipdroid.sipua

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/**
 * PenguinOS Liquid Glass home: floating nav capsule over Recents and Keypad.
 */
class SipHomeActivity : android.app.Activity(), SipCallController.Listener {

    private lateinit var statusPill: LinearLayout
    private lateinit var statusDot: ImageView
    private lateinit var statusText: TextView
    private lateinit var recentsPanel: View
    private lateinit var keypadPanel: View
    private lateinit var recentsTab: LinearLayout
    private lateinit var keypadTab: LinearLayout
    private lateinit var recentsLabel: TextView
    private lateinit var keypadLabel: TextView
    private lateinit var recentsIcon: ImageView
    private lateinit var keypadIcon: ImageView
    private lateinit var numberDisplay: EditText
    private lateinit var sipInput: EditText
    private lateinit var deleteKey: ImageButton
    private lateinit var adapter: SipRecentsAdapter
    private lateinit var recentList: ListView
    private lateinit var recentEmpty: View

    private var lastCallState = SipCallController.STATE_IDLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.sipdroid)
        bindViews()
        SipCallController.initialize(this)
        adapter = SipRecentsAdapter(this) { call -> startCall(call.number) }
        recentList.adapter = adapter
        wireTopBar()
        wireTabs()
        wireKeypad()
        wireActions()
        requestRuntimePermissions()
        SipCallController.loadAccount(this)?.let { account ->
            SipCallController.configure(
                this,
                account.username,
                account.password,
                account.server,
                account.port,
                account.transport,
            )
        }
    }

    private fun bindViews() {
        statusPill = findViewById(R.id.status_pill)
        statusDot = findViewById(R.id.status_dot)
        statusText = findViewById(R.id.status_text)
        recentsPanel = findViewById(R.id.recents_panel)
        keypadPanel = findViewById(R.id.keypad_panel)
        recentsTab = findViewById(R.id.recents_tab)
        keypadTab = findViewById(R.id.keypad_tab)
        recentsLabel = findViewById(R.id.recents_tab_label)
        keypadLabel = findViewById(R.id.keypad_tab_label)
        recentsIcon = findViewById(R.id.recents_tab_icon)
        keypadIcon = findViewById(R.id.keypad_tab_icon)
        numberDisplay = findViewById(R.id.txt_callee2)
        sipInput = findViewById(R.id.txt_callee)
        deleteKey = findViewById(R.id.kdel)
        recentList = findViewById(R.id.recent_list)
        recentEmpty = findViewById(R.id.recent_empty)
    }

    private fun wireTopBar() {
        findViewById<ImageButton>(R.id.settings_button).setOnClickListener {
            startActivity(Intent(this, SipSettingsActivity::class.java))
        }
        findViewById<ImageButton>(R.id.exit_button).setOnClickListener {
            SipCallController.unregister()
            finish()
        }
    }

    private fun wireTabs() {
        recentsTab.setOnClickListener { selectTab(recents = true) }
        keypadTab.setOnClickListener { selectTab(recents = false) }
    }

    private fun selectTab(recents: Boolean) {
        recentsPanel.visibility = if (recents) View.VISIBLE else View.GONE
        keypadPanel.visibility = if (recents) View.GONE else View.VISIBLE
        recentsTab.setBackgroundResource(if (recents) R.drawable.bg_tab_selected else 0)
        keypadTab.setBackgroundResource(if (recents) 0 else R.drawable.bg_tab_selected)
        recentsLabel.setTextColor(color(if (recents) R.color.text_primary else R.color.text_secondary))
        keypadLabel.setTextColor(color(if (recents) R.color.text_secondary else R.color.text_primary))
        recentsIcon.imageTintList = tint(if (recents) R.color.text_primary else R.color.text_secondary)
        keypadIcon.imageTintList = tint(if (recents) R.color.text_secondary else R.color.text_primary)
        if (recents) refreshRecents()
    }

    private fun wireKeypad() {
        val digits = mapOf(
            R.id.k1 to "1", R.id.k2 to "2", R.id.k3 to "3",
            R.id.k4 to "4", R.id.k5 to "5", R.id.k6 to "6",
            R.id.k7 to "7", R.id.k8 to "8", R.id.k9 to "9",
            R.id.kstar to "*", R.id.k0 to "0", R.id.kpound to "#",
        )
        for ((id, digit) in digits) {
            val key = findViewById<View>(id)
            key.setOnClickListener { pressKey(key, digit) }
            if (digit == "0") {
                key.setOnLongClickListener {
                    pressKey(key, "+")
                    true
                }
            }
        }
        deleteKey.setOnClickListener { deleteLast() }
        deleteKey.setOnLongClickListener {
            numberDisplay.setText("")
            updateDeleteVisibility()
            true
        }
    }

    private fun wireActions() {
        findViewById<ImageButton>(R.id.call_button).setOnClickListener {
            val target = if (sipInput.visibility == View.VISIBLE) {
                sipInput.text.toString().trim()
            } else {
                numberDisplay.text.toString().trim()
            }
            startCall(target)
        }
        findViewById<ImageButton>(R.id.sip_mode_button).setOnClickListener {
            val show = sipInput.visibility != View.VISIBLE
            sipInput.visibility = if (show) View.VISIBLE else View.GONE
            if (show) sipInput.requestFocus() else numberDisplay.requestFocus()
        }
    }

    private fun startCall(target: String) {
        if (target.isEmpty()) return
        if (!SipCallController.placeCall(target)) {
            Toast.makeText(this, "Not registered", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pressKey(key: View, digit: String) {
        key.animate().scaleX(0.92f).scaleY(0.92f).setDuration(60).withEndAction {
            key.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        }.start()
        numberDisplay.text.append(digit)
        updateNumberSize()
        updateDeleteVisibility()
    }

    private fun deleteLast() {
        val text = numberDisplay.text
        if (text.isNotEmpty()) {
            text.delete(text.length - 1, text.length)
            updateNumberSize()
            updateDeleteVisibility()
        }
    }

    private fun updateDeleteVisibility() {
        deleteKey.visibility =
            if (numberDisplay.text.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
    }

    private fun updateNumberSize() {
        val length = numberDisplay.text?.length ?: 0
        val size = when {
            length > 13 -> 21f
            length > 10 -> 27f
            else -> 36f
        }
        numberDisplay.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
    }

    private fun refreshRecents() {
        val calls = SipRecents.load(this)
        adapter.submit(calls)
        recentEmpty.visibility = if (calls.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateStatus(registered: Boolean) {
        runOnUiThread {
            statusPill.setBackgroundResource(
                if (registered) R.drawable.bg_status_online else R.drawable.bg_status_offline
            )
            statusDot.setBackgroundResource(
                if (registered) R.drawable.dot_green else R.drawable.dot_red
            )
            statusText.text = if (registered) "Online" else "Offline"
            statusText.setTextColor(
                color(if (registered) R.color.accent_call else R.color.incall_textEnded)
            )
        }
    }

    override fun onStart() {
        super.onStart()
        SipCallController.addListener(this)
        updateStatus(SipCallController.isRegistered())
        lastCallState = SipCallController.currentCallState()
    }

    override fun onStop() {
        SipCallController.removeListener(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshRecents()
        updateDeleteVisibility()
    }

    override fun onRegistrationState(registered: Boolean, reason: String) {
        updateStatus(registered)
    }

    override fun onCallState(state: Int, remoteUri: String, displayName: String, detail: String) {
        if (state != SipCallController.STATE_IDLE && lastCallState == SipCallController.STATE_IDLE) {
            runOnUiThread {
                startActivity(Intent(this, SipInCallActivity::class.java))
            }
        }
        lastCallState = state
    }

    override fun onMediaActive(active: Boolean, sampleRate: Int) {
    }

    private fun color(resource: Int): Int = getColor(resource)

    private fun tint(resource: Int) = android.content.res.ColorStateList.valueOf(getColor(resource))

    private fun requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val wanted = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.READ_CALL_LOG) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.READ_CALL_LOG)
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (wanted.isNotEmpty()) {
            requestPermissions(wanted.toTypedArray(), 1)
        }
    }
}
