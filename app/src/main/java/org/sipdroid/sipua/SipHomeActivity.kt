package org.sipdroid.sipua

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PenguinOS Liquid Glass home: floating nav capsule over Recents, Keypad and Stats.
 */
class SipHomeActivity : android.app.Activity(), SipCallController.Listener, SipAppUpdater.Listener {

    companion object {
        private const val TAB_RECENTS = 0
        private const val TAB_KEYPAD = 1
        private const val TAB_STATS = 2
        private const val REQ_RECORD_AUDIO = 2
        private const val PREFS_NATIVE = "sipdroid_native"
        private const val KEY_FULL_SCREEN_PROMPTED = "full_screen_prompted"
    }

    private val statsExecutor = Executors.newSingleThreadExecutor { Thread(it, "sip-stats") }
    private val balanceExecutor = Executors.newSingleThreadExecutor { Thread(it, "sip-balance") }
    private val balanceFetchInFlight = AtomicBoolean(false)
    private val recordingButtons = HashMap<Long, ImageButton>()

    private lateinit var statusPill: LinearLayout
    private lateinit var statusDot: ImageView
    private lateinit var statusText: TextView
    private lateinit var balancePill: TextView
    private lateinit var recentsPanel: View
    private lateinit var keypadPanel: View
    private lateinit var statsPanel: View
    private lateinit var recentsTab: LinearLayout
    private lateinit var keypadTab: LinearLayout
    private lateinit var statsTab: LinearLayout
    private lateinit var recentsLabel: TextView
    private lateinit var keypadLabel: TextView
    private lateinit var statsLabel: TextView
    private lateinit var recentsIcon: ImageView
    private lateinit var keypadIcon: ImageView
    private lateinit var statsIcon: ImageView
    private lateinit var periodAll: TextView
    private lateinit var period30d: TextView
    private lateinit var period7d: TextView
    private lateinit var statsTotalTime: TextView
    private lateinit var statsTotalCost: TextView
    private lateinit var statsTotalCalls: TextView
    private lateinit var statsAvgDuration: TextView
    private lateinit var statsTotalRecordings: TextView
    private lateinit var statsNumbersContainer: LinearLayout
    private lateinit var statsNumbersEmpty: TextView
    private lateinit var statsRecordingsContainer: LinearLayout
    private lateinit var statsRecordingsEmpty: TextView
    private lateinit var numberDisplay: EditText
    private lateinit var dialpadContainer: View
    private lateinit var dialpadSuggestionsCard: View
    private lateinit var dialpadSuggestionsContainer: LinearLayout
    private lateinit var contactsSearchPanel: View
    private lateinit var contactsSearchInput: EditText
    private lateinit var contactsList: ListView
    private lateinit var contactsEmpty: TextView
    private lateinit var sipModeButton: ImageButton
    private lateinit var deleteKey: ImageButton
    private lateinit var adapter: SipRecentsAdapter
    private lateinit var contactsAdapter: SipContactsAdapter
    private lateinit var recentList: ListView
    private lateinit var recentEmpty: View

    private var lastCallState = SipCallController.STATE_IDLE
    private var selectedTab = TAB_RECENTS
    private var selectedPeriodDays = 0
    private var contactsMode = false
    private var cachedContacts: List<PhoneContact> = emptyList()
    private var mediaPlayer: MediaPlayer? = null
    private var playingRecordingId: Long? = null
    private var pendingNotificationInstall = false
    private var lastReregisterClickAt = 0L
    private var appliedExpressiveTheme = false

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedExpressiveTheme = SipThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.sipdroid)
        bindViews()
        SipCallController.initialize(this)
        adapter = SipRecentsAdapter(
            this,
            onCall = { call -> startCall(call.number, call.name.orEmpty()) },
            onLongClick = { call -> showRecentMenu(call) },
        )
        recentList.adapter = adapter
        contactsAdapter = SipContactsAdapter(this) { contact ->
            startCall(contact.number, contact.name)
        }
        contactsList.adapter = contactsAdapter
        wireTopBar()
        wireTabs()
        wireStatsPeriods()
        wireKeypad()
        wireActions()
        if (savedInstanceState != null) {
            selectedPeriodDays = savedInstanceState.getInt("selected_period_days", 0)
            updatePeriodPill(periodAll, selectedPeriodDays == 0)
            updatePeriodPill(period30d, selectedPeriodDays == 30)
            updatePeriodPill(period7d, selectedPeriodDays == 7)
            val restoredTab = savedInstanceState.getInt("selected_tab", TAB_RECENTS)
            if (restoredTab != TAB_RECENTS) {
                selectTab(restoredTab)
            }
        }
        requestRuntimePermissions()
        loadContactsAsync()
        pendingNotificationInstall = intent?.getBooleanExtra(SipAppUpdater.EXTRA_INSTALL_UPDATE, false) == true
        SipAppUpdater.checkAndAutoDownload(this, force = false)
        // Only (re)configure when there is nothing to lose; never tear down an
        // active call or a registration that is already under way.
        if (needsRegistration()) {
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
        handleCallbackIntent(intent)
    }

    private fun needsRegistration(): Boolean {
        if (!SipCallController.isConfigured()) return true
        if (SipCallController.isRegistered()) return false
        if (SipCallController.currentCallState() != SipCallController.STATE_IDLE) return false
        val reason = SipCallController.registrationReason().trim()
        return !reason.equals("Connecting...", ignoreCase = true) &&
            !reason.equals("Registering", ignoreCase = true)
    }

    private fun bindViews() {
        statusPill = findViewById(R.id.status_pill)
        statusDot = findViewById(R.id.status_dot)
        statusText = findViewById(R.id.status_text)
        balancePill = findViewById(R.id.balance_pill)
        recentsPanel = findViewById(R.id.recents_panel)
        keypadPanel = findViewById(R.id.keypad_panel)
        statsPanel = findViewById(R.id.stats_panel)
        recentsTab = findViewById(R.id.recents_tab)
        keypadTab = findViewById(R.id.keypad_tab)
        statsTab = findViewById(R.id.stats_tab)
        recentsLabel = findViewById(R.id.recents_tab_label)
        keypadLabel = findViewById(R.id.keypad_tab_label)
        statsLabel = findViewById(R.id.stats_tab_label)
        recentsIcon = findViewById(R.id.recents_tab_icon)
        keypadIcon = findViewById(R.id.keypad_tab_icon)
        statsIcon = findViewById(R.id.stats_tab_icon)
        periodAll = findViewById(R.id.period_all)
        period30d = findViewById(R.id.period_30d)
        period7d = findViewById(R.id.period_7d)
        statsTotalTime = findViewById(R.id.stats_total_time)
        statsTotalCost = findViewById(R.id.stats_total_cost)
        statsTotalCalls = findViewById(R.id.stats_total_calls)
        statsAvgDuration = findViewById(R.id.stats_avg_duration)
        statsTotalRecordings = findViewById(R.id.stats_total_recordings)
        statsNumbersContainer = findViewById(R.id.stats_numbers_container)
        statsNumbersEmpty = findViewById(R.id.stats_numbers_empty)
        statsRecordingsContainer = findViewById(R.id.stats_recordings_container)
        statsRecordingsEmpty = findViewById(R.id.stats_recordings_empty)
        numberDisplay = findViewById(R.id.txt_callee2)
        dialpadContainer = findViewById(R.id.dialpad_container)
        dialpadSuggestionsCard = findViewById(R.id.dialpad_suggestions_card)
        dialpadSuggestionsContainer = findViewById(R.id.dialpad_suggestions_container)
        contactsSearchPanel = findViewById(R.id.contacts_search_panel)
        contactsSearchInput = findViewById(R.id.contacts_search_input)
        contactsList = findViewById(R.id.contacts_list)
        contactsEmpty = findViewById(R.id.contacts_empty)
        sipModeButton = findViewById(R.id.sip_mode_button)
        deleteKey = findViewById(R.id.kdel)
        recentList = findViewById(R.id.recent_list)
        recentEmpty = findViewById(R.id.recent_empty)
    }

    private fun wireTopBar() {
        statusPill.setOnClickListener {
            if (SipCallController.currentCallState() != SipCallController.STATE_IDLE) {
                Toast.makeText(this, "Call in progress", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastReregisterClickAt < 1500L) return@setOnClickListener
            lastReregisterClickAt = now
            statusPill.animate()
                .alpha(0.6f)
                .setDuration(80)
                .withEndAction { statusPill.animate().alpha(1f).setDuration(120).start() }
                .start()
            if (SipCallController.register(this)) {
                Toast.makeText(this, "Re-registering...", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "No SIP account configured", Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, SipSettingsActivity::class.java))
            }
        }
        balancePill.setOnClickListener { refreshBalance(showFeedback = true) }
        findViewById<ImageButton>(R.id.settings_button).setOnClickListener {
            startActivity(Intent(this, SipSettingsActivity::class.java))
        }
        findViewById<ImageButton>(R.id.exit_button).setOnClickListener {
            SipCallController.unregister()
            finish()
        }
    }

    private fun wireTabs() {
        recentsTab.setOnClickListener { selectTab(TAB_RECENTS) }
        keypadTab.setOnClickListener { selectTab(TAB_KEYPAD) }
        statsTab.setOnClickListener { selectTab(TAB_STATS) }
    }

    private fun wireStatsPeriods() {
        periodAll.setOnClickListener { selectPeriod(0) }
        period30d.setOnClickListener { selectPeriod(30) }
        period7d.setOnClickListener { selectPeriod(7) }
    }

    private fun selectPeriod(days: Int) {
        selectedPeriodDays = days
        updatePeriodPill(periodAll, days == 0)
        updatePeriodPill(period30d, days == 30)
        updatePeriodPill(period7d, days == 7)
        refreshStats()
    }

    private fun updatePeriodPill(view: TextView, selected: Boolean) {
        view.setBackgroundResource(
            if (selected) SipThemeManager.resolveResourceId(this, R.attr.sipActiveTabBackground) else 0,
        )
        view.setTextColor(
            attrColor(if (selected) R.attr.sipOnSecondaryContainer else R.attr.sipTextSecondary),
        )
        if (selected) {
            SipThemeManager.pulseSpring(view)
        }
    }

    private fun selectTab(tab: Int) {
        selectedTab = tab
        if (tab != TAB_STATS) {
            stopPlayback()
        }
        if (tab != TAB_KEYPAD) {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(contactsSearchInput.windowToken, 0)
        }
        recentsPanel.visibility = if (tab == TAB_RECENTS) View.VISIBLE else View.GONE
        keypadPanel.visibility = if (tab == TAB_KEYPAD) View.VISIBLE else View.GONE
        statsPanel.visibility = if (tab == TAB_STATS) View.VISIBLE else View.GONE

        applyTabStyle(recentsTab, recentsIcon, recentsLabel, tab == TAB_RECENTS)
        applyTabStyle(keypadTab, keypadIcon, keypadLabel, tab == TAB_KEYPAD)
        applyTabStyle(statsTab, statsIcon, statsLabel, tab == TAB_STATS)

        when (tab) {
            TAB_RECENTS -> refreshRecents()
            TAB_STATS -> refreshStats()
        }
    }

    private fun applyTabStyle(tabView: LinearLayout, icon: ImageView, label: TextView, selected: Boolean) {
        tabView.setBackgroundResource(
            if (selected) SipThemeManager.resolveResourceId(this, R.attr.sipActiveTabBackground) else 0,
        )
        val colorAttr = if (selected) R.attr.sipOnSecondaryContainer else R.attr.sipTextSecondary
        label.setTextColor(attrColor(colorAttr))
        icon.imageTintList = attrTint(colorAttr)
        if (selected) {
            SipThemeManager.pulseSpring(tabView)
        }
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
            SipThemeManager.attachExpressivePressMotion(key, scaleDown = 0.90f)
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
            updateNumberSize()
            updateDeleteVisibility()
            updateDialpadSuggestions()
            true
        }
    }

    private fun wireActions() {
        val callButton = findViewById<ImageButton>(R.id.call_button)
        SipThemeManager.attachExpressivePressMotion(callButton, scaleDown = 0.91f)
        callButton.setOnClickListener {
            callFromCurrentInput()
        }
        SipThemeManager.attachExpressivePressMotion(recentsTab, scaleDown = 0.94f)
        SipThemeManager.attachExpressivePressMotion(keypadTab, scaleDown = 0.94f)
        SipThemeManager.attachExpressivePressMotion(statsTab, scaleDown = 0.94f)
        sipModeButton.setOnClickListener {
            setContactsMode(!contactsMode)
        }
        contactsSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                contactsAdapter.filter(s?.toString().orEmpty())
                updateContactsEmpty()
            }
        })
        contactsSearchInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                callFromCurrentInput()
                true
            } else {
                false
            }
        }
    }

    private fun callFromCurrentInput() {
        if (contactsMode) {
            val raw = contactsSearchInput.text.toString().trim()
            val top = contactsAdapter.topMatch()
            val looksLikeDialable = raw.isNotEmpty() && (
                raw.contains('@') ||
                    raw.startsWith("sip:", ignoreCase = true) ||
                    raw.all { it.isDigit() || it in "+*#- ()" }
                )
            if (looksLikeDialable) {
                startCall(raw)
            } else if (top != null) {
                startCall(top.number, top.name)
            }
            return
        }
        startCall(numberDisplay.text.toString().trim())
    }

    private fun setContactsMode(enabled: Boolean) {
        contactsMode = enabled
        contactsSearchPanel.visibility = if (enabled) View.VISIBLE else View.GONE
        dialpadContainer.visibility = if (enabled) View.GONE else View.VISIBLE
        deleteKey.visibility = if (enabled) View.INVISIBLE else {
            if (numberDisplay.text.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
        }
        sipModeButton.imageTintList = attrTint(if (enabled) R.attr.sipPrimary else R.attr.sipTextSecondary)
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (enabled) {
            loadContactsAsync()
            contactsSearchInput.requestFocus()
            imm?.showSoftInput(contactsSearchInput, InputMethodManager.SHOW_IMPLICIT)
        } else {
            imm?.hideSoftInputFromWindow(contactsSearchInput.windowToken, 0)
        }
        updateDialpadSuggestions()
    }

    private fun loadContactsAsync() {
        statsExecutor.execute {
            val loaded = SipContacts.load(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                cachedContacts = loaded
                contactsAdapter.submit(loaded)
                updateContactsEmpty()
                updateDialpadSuggestions()
            }
        }
    }

    private fun updateDialpadSuggestions() {
        if (contactsMode) {
            dialpadSuggestionsCard.visibility = View.GONE
            return
        }
        val query = numberDisplay.text?.toString().orEmpty()
        val matches = SipContacts.matchDialpad(cachedContacts, query, limit = 3)
        dialpadSuggestionsContainer.removeAllViews()
        if (matches.isEmpty()) {
            dialpadSuggestionsCard.visibility = View.GONE
            return
        }
        dialpadSuggestionsCard.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(this)
        matches.forEachIndexed { index, contact ->
            if (index > 0) addDivider(dialpadSuggestionsContainer)
            val row = inflater.inflate(R.layout.item_recent_call, dialpadSuggestionsContainer, false)
            row.findViewById<TextView>(R.id.recent_title).text = contact.name
            row.findViewById<View>(R.id.recent_count).visibility = View.GONE
            row.findViewById<View>(R.id.recent_type_icon).visibility = View.GONE
            row.findViewById<TextView>(R.id.recent_subtitle).text = contact.number
            row.findViewById<View>(R.id.recent_avatar_icon).visibility = View.GONE
            val avatarText = row.findViewById<TextView>(R.id.recent_avatar_text)
            avatarText.visibility = View.VISIBLE
            avatarText.text = SipRecents.initial(contact.name)
            val avatarBg = row.findViewById<FrameLayout>(R.id.recent_avatar_bg)
            (avatarBg.background as? GradientDrawable)?.setColor(SipRecents.avatarColor(contact.name))
            row.findViewById<ImageButton>(R.id.recent_call_btn).setOnClickListener {
                startCall(contact.number, contact.name)
            }
            row.setOnClickListener {
                startCall(contact.number, contact.name)
            }
            row.setOnLongClickListener {
                numberDisplay.setText(contact.number)
                numberDisplay.setSelection(contact.number.length)
                updateNumberSize()
                updateDeleteVisibility()
                updateDialpadSuggestions()
                true
            }
            dialpadSuggestionsContainer.addView(row)
        }
    }

    private fun updateContactsEmpty() {
        if (!contactsMode) return
        val hasPerm = checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
        contactsEmpty.text = if (!hasPerm) {
            "Contacts permission required"
        } else if (contactsSearchInput.text.isNullOrBlank()) {
            "No contacts on device"
        } else {
            "No matching contacts"
        }
        contactsEmpty.visibility = if (contactsAdapter.count == 0) View.VISIBLE else View.GONE
    }

    private fun startCall(target: String, displayName: String = "") {
        if (target.isEmpty()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(
                this,
                "Microphone permission is required to place calls",
                Toast.LENGTH_SHORT,
            ).show()
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        if (!SipCallController.placeCall(target, displayName)) {
            Toast.makeText(this, "Not registered", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showRecentMenu(call: RecentCall) {
        val label = call.name?.takeIf { it.isNotBlank() } ?: call.number
        val options = arrayOf("Edit before calling", "Copy number", "Call")
        AlertDialog.Builder(this)
            .setTitle(label)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> prefillDialpad(call.number)
                    1 -> copyNumber(call.number)
                    2 -> startCall(call.number, call.name.orEmpty())
                }
            }
            .show()
    }

    private fun prefillDialpad(number: String) {
        numberDisplay.setText(number)
        numberDisplay.setSelection(number.length)
        updateNumberSize()
        updateDeleteVisibility()
        updateDialpadSuggestions()
        selectTab(TAB_KEYPAD)
    }

    private fun copyNumber(number: String) {
        if (number.isBlank()) return
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("number", number))
        Toast.makeText(this, "Number copied", Toast.LENGTH_SHORT).show()
    }

    /** Handles the missed-call notification's "Call back" action. */
    private fun handleCallbackIntent(intent: Intent?) {
        if (intent?.action != SipCallService.ACTION_CALLBACK) return
        val number = intent.getStringExtra(SipCallService.EXTRA_NUMBER)?.trim().orEmpty()
        if (number.isEmpty()) return
        prefillDialpad(number)
        startCall(number, "")
    }

    private fun pressKey(key: View, digit: String) {
        key.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        key.animate().scaleX(0.92f).scaleY(0.92f).setDuration(60).withEndAction {
            key.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        }.start()
        numberDisplay.text.append(digit)
        updateNumberSize()
        updateDeleteVisibility()
        updateDialpadSuggestions()
    }

    private fun deleteLast() {
        val text = numberDisplay.text
        if (text.isNotEmpty()) {
            text.delete(text.length - 1, text.length)
            updateNumberSize()
            updateDeleteVisibility()
            updateDialpadSuggestions()
        }
    }

    private fun updateDeleteVisibility() {
        deleteKey.visibility =
            if (contactsMode || numberDisplay.text.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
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
        statsExecutor.execute {
            val calls = SipRecents.load(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                adapter.submit(calls)
                recentEmpty.visibility = if (calls.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun refreshStats() {
        val since = if (selectedPeriodDays > 0) {
            System.currentTimeMillis() - TimeUnit.DAYS.toMillis(selectedPeriodDays.toLong())
        } else {
            0L
        }
        statsExecutor.execute {
            val db = SipCallStatsDb.get(this)
            val summary = db.getSummary(since)
            val allNumbers = db.getPerNumberStats(since, limit = 500)
            val numbers = allNumbers.take(50)
            val totalCost = allNumbers.sumOf { it.totalCostBdt }
            val recordings = db.getRecordings(limit = 100)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderStats(summary, totalCost, numbers, recordings)
            }
        }
    }

    private fun renderStats(
        summary: SipCallStatsDb.StatsSummary,
        totalCost: Double,
        numbers: List<SipCallStatsDb.NumberStat>,
        recordings: List<SipCallStatsDb.CallRecording>,
    ) {
        statsTotalTime.text = SipCallStatsDb.formatDuration(summary.totalDurationSec)
        statsTotalCost.text = SipCallRates.formatCost(totalCost)
        statsTotalCalls.text = summary.totalCalls.toString()
        val avgSec = if (summary.answeredCalls > 0) summary.totalDurationSec / summary.answeredCalls else 0L
        statsAvgDuration.text = SipCallStatsDb.formatDuration(avgSec)
        statsTotalRecordings.text = recordings.size.toString()

        val inflater = LayoutInflater.from(this)
        statsNumbersContainer.removeAllViews()
        statsNumbersEmpty.visibility = if (numbers.isEmpty()) View.VISIBLE else View.GONE
        val maxDuration = numbers.maxOfOrNull { it.totalDurationSec }?.coerceAtLeast(1L) ?: 1L
        numbers.forEachIndexed { index, stat ->
            if (index > 0) addDivider(statsNumbersContainer)
            val row = inflater.inflate(R.layout.item_number_stat, statsNumbersContainer, false)
            val label = stat.displayName.ifBlank { stat.number }
            val rate = SipCallRates.ratePerMin(stat.number)
            val cost = stat.totalCostBdt
            val avatarBg = row.findViewById<FrameLayout>(R.id.stat_avatar_bg)
            (avatarBg.background as? GradientDrawable)?.setColor(SipRecents.avatarColor(label))
            row.findViewById<TextView>(R.id.stat_avatar_text).text = SipRecents.initial(label)
            row.findViewById<TextView>(R.id.stat_title).text = label
            val callsWord = if (stat.callCount == 1) "call" else "calls"
            val parts = ArrayList<String>()
            parts.add("${stat.callCount} $callsWord")
            if (stat.displayName.isNotBlank() && stat.displayName != stat.number) {
                parts.add(stat.number)
            }
            parts.add(SipCallRates.formatRate(rate))
            if (stat.recordingCount > 0) {
                parts.add("${stat.recordingCount} rec")
            }
            row.findViewById<TextView>(R.id.stat_subtitle).text = parts.joinToString(" · ")
            row.findViewById<TextView>(R.id.stat_duration).text =
                SipCallStatsDb.formatDuration(stat.totalDurationSec)
            val costView = row.findViewById<TextView>(R.id.stat_cost)
            costView.text = if (cost <= 0.0) "Free" else SipCallRates.formatCost(cost)
            costView.setTextColor(
                attrColor(if (cost <= 0.0) R.attr.sipCallAccent else R.attr.sipTextSecondary),
            )
            val progress = row.findViewById<ProgressBar>(R.id.stat_progress)
            progress.progress = if (stat.totalDurationSec > 0L) {
                ((stat.totalDurationSec * 1000L) / maxDuration).toInt().coerceIn(25, 1000)
            } else {
                0
            }
            row.setOnClickListener { startCall(stat.number, stat.displayName) }
            statsNumbersContainer.addView(row)
        }

        recordingButtons.clear()
        statsRecordingsContainer.removeAllViews()
        statsRecordingsEmpty.visibility = if (recordings.isEmpty()) View.VISIBLE else View.GONE
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        recordings.forEachIndexed { index, rec ->
            if (index > 0) addDivider(statsRecordingsContainer)
            val row = inflater.inflate(R.layout.item_recording, statsRecordingsContainer, false)
            val label = rec.displayName.ifBlank { rec.number }
            row.findViewById<TextView>(R.id.rec_title).text = label
            row.findViewById<TextView>(R.id.rec_subtitle).text =
                "${dateFormat.format(Date(rec.startedAt))} · ${SipCallStatsDb.formatDuration(rec.durationSec)}"

            val playBtn = row.findViewById<ImageButton>(R.id.rec_play_btn)
            recordingButtons[rec.id] = playBtn
            updatePlayButton(playBtn, playingRecordingId == rec.id)
            playBtn.setOnClickListener { togglePlayback(rec) }

            row.findViewById<ImageButton>(R.id.rec_share_btn).setOnClickListener {
                shareRecording(rec)
            }
            row.findViewById<ImageButton>(R.id.rec_delete_btn).setOnClickListener {
                confirmDeleteRecording(rec)
            }
            statsRecordingsContainer.addView(row)
        }
    }

    private fun addDivider(container: LinearLayout) {
        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                resources.displayMetrics.density.toInt().coerceAtLeast(1),
            )
            setBackgroundColor(attrColor(R.attr.sipDivider))
        }
        container.addView(divider)
    }

    private fun togglePlayback(recording: SipCallStatsDb.CallRecording) {
        if (playingRecordingId == recording.id) {
            stopPlayback()
            return
        }
        stopPlayback()
        val file = File(recording.path)
        if (!file.exists()) {
            Toast.makeText(this, "Recording file missing", Toast.LENGTH_SHORT).show()
            refreshStats()
            return
        }
        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(recording.path)
                prepare()
                setOnCompletionListener { stopPlayback() }
                start()
            }
            mediaPlayer = player
            playingRecordingId = recording.id
            recordingButtons[recording.id]?.let { updatePlayButton(it, true) }
        } catch (error: Exception) {
            Toast.makeText(this, "Unable to play recording", Toast.LENGTH_SHORT).show()
            stopPlayback()
        }
    }

    private fun stopPlayback() {
        val currentId = playingRecordingId
        playingRecordingId = null
        currentId?.let { id -> recordingButtons[id]?.let { updatePlayButton(it, false) } }
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun updatePlayButton(button: ImageButton, playing: Boolean) {
        button.isSelected = playing
        button.setImageResource(if (playing) R.drawable.ic_vec_stop else R.drawable.ic_vec_play)
        val tintColor = attrColor(if (playing) R.attr.sipActiveToggleTint else R.attr.sipTextPrimary)
        button.imageTintList = android.content.res.ColorStateList.valueOf(tintColor)
    }

    private fun shareRecording(recording: SipCallStatsDb.CallRecording) {
        val file = File(recording.path)
        if (!file.exists()) {
            Toast.makeText(this, "Recording file missing", Toast.LENGTH_SHORT).show()
            refreshStats()
            return
        }
        val uri = SipRecordingProvider.uriFor(this, file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newRawUri("Call recording", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share recording"))
    }

    private fun confirmDeleteRecording(recording: SipCallStatsDb.CallRecording) {
        val label = recording.displayName.ifBlank { recording.number }
        AlertDialog.Builder(this)
            .setTitle("Delete recording?")
            .setMessage("Remove the audio recording for $label? Call duration statistics will be kept.")
            .setPositiveButton("Delete") { _, _ ->
                if (playingRecordingId == recording.id) {
                    stopPlayback()
                }
                statsExecutor.execute {
                    SipCallStatsDb.get(this).deleteRecording(recording.id)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) refreshStats()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateStatus(
        registered: Boolean,
        reason: String = SipCallController.registrationReason(),
    ) {
        runOnUiThread {
            val connecting = !registered &&
                (reason.equals("Connecting...", ignoreCase = true) ||
                    reason.equals("Registering", ignoreCase = true))
            statusPill.setBackgroundResource(
                SipThemeManager.resolveResourceId(
                    this,
                    if (registered) R.attr.sipStatusOnlineBackground else R.attr.sipStatusOfflineBackground,
                ),
            )
            statusDot.setBackgroundResource(
                if (registered) R.drawable.dot_green else R.drawable.dot_red
            )
            statusText.text = when {
                registered -> "Online"
                connecting -> "Connecting"
                else -> "Offline"
            }
            statusText.setTextColor(
                attrColor(
                    when {
                        registered -> R.attr.sipCallAccent
                        connecting -> R.attr.sipPrimary
                        else -> R.attr.sipError
                    },
                ),
            )
        }
    }

    override fun onStart() {
        super.onStart()
        SipCallController.addListener(this)
        SipAppUpdater.addListener(this)
        updateStatus(SipCallController.isRegistered(), SipCallController.registrationReason())
        lastCallState = SipCallController.currentCallState()
    }

    override fun onStop() {
        stopPlayback()
        SipAppUpdater.removeListener(this)
        SipCallController.removeListener(this)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCallbackIntent(intent)
        if (intent.getBooleanExtra(SipAppUpdater.EXTRA_INSTALL_UPDATE, false)) {
            pendingNotificationInstall = true
            val st = SipAppUpdater.currentState()
            val apk = st.apkFile
            if (st.status == SipAppUpdater.Status.READY && apk != null && apk.exists()) {
                pendingNotificationInstall = false
                SipAppUpdater.installApk(this, apk)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("selected_tab", selectedTab)
        outState.putInt("selected_period_days", selectedPeriodDays)
    }

    override fun onDestroy() {
        balanceExecutor.shutdownNow()
        statsExecutor.shutdown()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (SipThemeManager.isExpressiveEnabled(this) != appliedExpressiveTheme) {
            recreate()
            return
        }
        refreshRecents()
        if (selectedTab == TAB_STATS) {
            refreshStats()
        }
        loadContactsAsync()
        refreshBalance()
        updateDeleteVisibility()
        SipAppUpdater.resumePendingInstall(this)
        val st = SipAppUpdater.currentState()
        val apk = st.apkFile
        if (pendingNotificationInstall && st.status == SipAppUpdater.Status.READY && apk != null && apk.exists()) {
            pendingNotificationInstall = false
            SipAppUpdater.installApk(this, apk)
        }
        maybePromptFullScreenIntent()
    }

    /** One-time nudge so Android 14+ can wake the lock screen for calls. */
    private fun maybePromptFullScreenIntent() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        if (!SipCallController.isRegistered()) return
        if (SipCallController.currentCallState() != SipCallController.STATE_IDLE) return
        val notifications = getSystemService(NotificationManager::class.java) ?: return
        if (notifications.canUseFullScreenIntent()) return
        val prefs = getSharedPreferences(PREFS_NATIVE, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_FULL_SCREEN_PROMPTED, false)) return
        prefs.edit().putBoolean(KEY_FULL_SCREEN_PROMPTED, true).apply()
        AlertDialog.Builder(this)
            .setTitle("Incoming calls on the lock screen")
            .setMessage(
                "Allow full-screen notifications for Sipdroid so incoming calls can wake " +
                    "the lock screen. You can change this later in Settings.",
            )
            .setPositiveButton("Open settings") { _, _ ->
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
            .setNegativeButton("Later", null)
            .show()
    }

    override fun onUpdateState(state: SipAppUpdater.UpdateState) {
        if (isFinishing || isDestroyed) return
        if (state.status == SipAppUpdater.Status.READY) {
            val apk = state.apkFile
            if (pendingNotificationInstall && apk != null && apk.exists()) {
                pendingNotificationInstall = false
                SipAppUpdater.installApk(this, apk)
            } else {
                SipAppUpdater.showInstallPromptIfReady(this)
            }
        }
    }

    override fun onRegistrationState(registered: Boolean, reason: String) {
        updateStatus(registered, reason)
        if (registered) {
            refreshBalance()
        }
    }

    override fun onCallState(state: Int, remoteUri: String, displayName: String, detail: String) {
        if (state != SipCallController.STATE_IDLE && lastCallState == SipCallController.STATE_IDLE) {
            runOnUiThread {
                startActivity(Intent(this, SipInCallActivity::class.java))
            }
        } else if (state == SipCallController.STATE_IDLE && lastCallState != SipCallController.STATE_IDLE) {
            refreshBalance()
        }
        lastCallState = state
    }

    private fun refreshBalance(showFeedback: Boolean = false) {
        if (!AmarIpBalanceClient.isEnabled(this)) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    balancePill.visibility = View.GONE
                }
            }
            return
        }
        val account = SipCallController.loadAccount(this)
        if (!AmarIpBalanceClient.isSupportedAccount(account)) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    balancePill.visibility = View.GONE
                }
            }
            return
        }
        val activeAccount = account ?: return
        val cached = AmarIpBalanceClient.loadCached(this, activeAccount.username)
        if (cached != null) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && AmarIpBalanceClient.isEnabled(this)) {
                    balancePill.text = AmarIpBalanceClient.formatBalance(cached)
                    balancePill.visibility = View.VISIBLE
                }
            }
        }
        if (!balanceFetchInFlight.compareAndSet(false, true)) return
        balanceExecutor.execute {
            try {
                val fresh = AmarIpBalanceClient.fetchBalance(this, activeAccount)
                runOnUiThread {
                    if (isFinishing || isDestroyed || !AmarIpBalanceClient.isEnabled(this)) {
                        return@runOnUiThread
                    }
                    if (fresh != null) {
                        balancePill.text = AmarIpBalanceClient.formatBalance(fresh)
                        balancePill.visibility = View.VISIBLE
                        if (showFeedback) {
                            Toast.makeText(
                                this,
                                "Balance: ${AmarIpBalanceClient.formatBalance(fresh)}",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    } else if (showFeedback) {
                        Toast.makeText(this, "Could not refresh balance", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                balanceFetchInFlight.set(false)
            }
        }
    }

    override fun onMediaActive(active: Boolean, sampleRate: Int) {
    }

    override fun onCallHistoryUpdated() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            refreshRecents()
            if (selectedTab == TAB_STATS) {
                refreshStats()
            }
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (selectedTab == TAB_KEYPAD && contactsMode) {
            setContactsMode(false)
            return
        }
        super.onBackPressed()
    }

    private fun attrColor(attrRes: Int): Int = SipThemeManager.resolveColor(this, attrRes)

    private fun attrTint(attrRes: Int) = SipThemeManager.resolveColorStateList(this, attrRes)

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
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.READ_CONTACTS)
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
