package com.airfiber.dialer

import android.Manifest
import android.animation.Animator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.security.SecureRandom
import java.util.Calendar
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private enum class Page { KEYPAD, RECENTS, CONTACTS, FAVORITES }
    private enum class StatusTone { OK, WARN, BAD, MUTED }

    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val lookup = Executors.newSingleThreadExecutor()
    private lateinit var dialer: View
    private lateinit var callScreen: View
    private lateinit var statusView: TextView
    private lateinit var numberField: EditText
    private lateinit var backspace: ImageButton
    private lateinit var matchName: TextView
    private lateinit var suggestions: LinearLayout
    private lateinit var keypad: LinearLayout
    private lateinit var callButton: ImageButton
    private lateinit var pageKeypad: View
    private lateinit var pageRecents: View
    private lateinit var pageContacts: View
    private lateinit var pageFavorites: View
    private lateinit var history: RecyclerView
    private lateinit var recentEmpty: TextView
    private lateinit var filterAll: TextView
    private lateinit var filterMissed: TextView
    private lateinit var contactQuery: EditText
    private lateinit var contactList: RecyclerView
    private lateinit var contactsEmpty: View
    private lateinit var contactsEmptyText: TextView
    private lateinit var allowContacts: View
    private lateinit var favoriteList: RecyclerView
    private lateinit var favoritesEmpty: TextView
    private lateinit var tabKeypad: View
    private lateinit var tabKeypadIcon: ImageView
    private lateinit var tabKeypadLabel: TextView
    private lateinit var tabRecents: View
    private lateinit var tabRecentsIcon: ImageView
    private lateinit var tabRecentsLabel: TextView
    private lateinit var missedDot: View
    private lateinit var tabContacts: View
    private lateinit var tabContactsIcon: ImageView
    private lateinit var tabContactsLabel: TextView
    private lateinit var tabFavorites: View
    private lateinit var tabFavoritesIcon: ImageView
    private lateinit var tabFavoritesLabel: TextView
    private lateinit var pulseRing: View
    private lateinit var avatarPhoto: ImageView
    private lateinit var avatar: TextView
    private lateinit var peerView: TextView
    private lateinit var peerNumber: TextView
    private lateinit var callStateView: TextView
    private lateinit var callControls: View
    private lateinit var muteButton: ImageButton
    private lateinit var muteLabel: TextView
    private lateinit var holdButton: ImageButton
    private lateinit var holdLabel: TextView
    private lateinit var speakerButton: ImageButton
    private lateinit var speakerLabel: TextView
    private lateinit var hangupButton: View
    private lateinit var incomingActions: View
    private lateinit var answerButton: ImageButton
    private lateinit var declineButton: ImageButton
    private lateinit var favorites: FavoritesStore
    private val recentAdapter = PeopleAdapter(::openPerson, ::callPerson, ::toggleFavorite)
    private val contactAdapter = PeopleAdapter(::openPerson, ::callPerson, ::toggleFavorite)
    private val favoriteAdapter = PeopleAdapter(::openPerson, ::callPerson, ::toggleFavorite)
    private var line: LineStatus? = null
    private var pending: (() -> Unit)? = null
    private var poller: PhoneClient? = null
    private var partyName: String? = null
    private var namingFromCode = false
    private var endedAt = 0L
    private var page: Page? = null
    private var historyFilter = "all"
    private var historyCache: List<RecentCall> = emptyList()
    private var historySignature = ""
    private var historyReady = false
    private var suggestionSignature = ""
    private var suggestGeneration = 0
    @Volatile private var directory: List<PhoneContact> = emptyList()
    private var contactsLoadedAt = 0L
    private var callVisible: Boolean? = null
    private var pulsing = false
    private val pulseAnimators = ArrayList<Animator>()

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pending
        pending = null
        if (granted) action?.invoke() else showStatus(getString(R.string.mic_required), StatusTone.WARN)
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        pending?.invoke()
        pending = null
    }

    private val contactsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) ensureContacts(force = true) else showStatus(getString(R.string.contacts_required), StatusTone.WARN)
    }

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, if (onCallScreen()) 1000 else 2000)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val phase = CallBus.phase
            if (phase == "ended") {
                if (endedAt == 0L) endedAt = SystemClock.elapsedRealtime()
                if (isIncoming(line) || SystemClock.elapsedRealtime() - endedAt > 2200) {
                    endedAt = 0
                    CallBus.publish("idle", "")
                } else {
                    render()
                }
            } else {
                endedAt = 0
                if (phase == "live" || phase == "setup") render()
            }
            main.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applySystemBars()
        bindViews()
        favorites = FavoritesStore(getSharedPreferences(PREFS, MODE_PRIVATE))
        buildKeypad()
        wireActions()
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getString(KEY_TOKEN, null) == null) {
            prefs.edit().putString(KEY_TOKEN, newToken()).apply()
        }
        historyFilter = savedInstanceState?.getString(STATE_FILTER) ?: "all"
        val restored = savedInstanceState?.getString(STATE_PAGE)?.let { name ->
            runCatching { Page.valueOf(name) }.getOrNull()
        } ?: Page.KEYPAD
        showPage(restored, animate = false)
        styleFilters()
        publishRecents()
        publishContacts()
        publishFavorites()
    }

    override fun onStart() {
        super.onStart()
        CallBus.listener = { render() }
        main.post(poll)
        main.post(tick)
        ensureContacts(force = false)
        render()
    }

    override fun onStop() {
        CallBus.listener = null
        main.removeCallbacks(poll)
        main.removeCallbacks(tick)
        setPulsing(false)
        super.onStop()
    }

    override fun onDestroy() {
        pulseAnimators.forEach { it.cancel() }
        pulseAnimators.clear()
        work.shutdownNow()
        lookup.shutdownNow()
        poller?.close()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        page?.let { outState.putString(STATE_PAGE, it.name) }
        outState.putString(STATE_FILTER, historyFilter)
    }

    private fun bindViews() {
        dialer = findViewById(R.id.dialer)
        callScreen = findViewById(R.id.callScreen)
        statusView = findViewById(R.id.status)
        numberField = findViewById(R.id.number)
        backspace = findViewById(R.id.backspace)
        matchName = findViewById(R.id.matchName)
        suggestions = findViewById(R.id.suggestions)
        keypad = findViewById(R.id.keypad)
        callButton = findViewById(R.id.call)
        pageKeypad = findViewById(R.id.pageKeypad)
        pageRecents = findViewById(R.id.pageRecents)
        pageContacts = findViewById(R.id.pageContacts)
        pageFavorites = findViewById(R.id.pageFavorites)
        history = findViewById(R.id.history)
        recentEmpty = findViewById(R.id.recentEmpty)
        filterAll = findViewById(R.id.filterAll)
        filterMissed = findViewById(R.id.filterMissed)
        contactQuery = findViewById(R.id.contactQuery)
        contactList = findViewById(R.id.contactList)
        contactsEmpty = findViewById(R.id.contactsEmpty)
        contactsEmptyText = findViewById(R.id.contactsEmptyText)
        allowContacts = findViewById(R.id.allowContacts)
        favoriteList = findViewById(R.id.favoriteList)
        favoritesEmpty = findViewById(R.id.favoritesEmpty)
        tabKeypad = findViewById(R.id.tabKeypad)
        tabKeypadIcon = findViewById(R.id.tabKeypadIcon)
        tabKeypadLabel = findViewById(R.id.tabKeypadLabel)
        tabRecents = findViewById(R.id.tabRecents)
        tabRecentsIcon = findViewById(R.id.tabRecentsIcon)
        tabRecentsLabel = findViewById(R.id.tabRecentsLabel)
        missedDot = findViewById(R.id.missedDot)
        tabContacts = findViewById(R.id.tabContacts)
        tabContactsIcon = findViewById(R.id.tabContactsIcon)
        tabContactsLabel = findViewById(R.id.tabContactsLabel)
        tabFavorites = findViewById(R.id.tabFavorites)
        tabFavoritesIcon = findViewById(R.id.tabFavoritesIcon)
        tabFavoritesLabel = findViewById(R.id.tabFavoritesLabel)
        pulseRing = findViewById(R.id.pulseRing)
        avatarPhoto = findViewById(R.id.avatarPhoto)
        avatar = findViewById(R.id.avatar)
        peerView = findViewById(R.id.peer)
        peerNumber = findViewById(R.id.peerNumber)
        callStateView = findViewById(R.id.callState)
        callControls = findViewById(R.id.callControls)
        muteButton = findViewById(R.id.mute)
        muteLabel = findViewById(R.id.muteLabel)
        holdButton = findViewById(R.id.hold)
        holdLabel = findViewById(R.id.holdLabel)
        speakerButton = findViewById(R.id.speaker)
        speakerLabel = findViewById(R.id.speakerLabel)
        hangupButton = findViewById(R.id.hangup)
        incomingActions = findViewById(R.id.incomingActions)
        answerButton = findViewById(R.id.answer)
        declineButton = findViewById(R.id.decline)
    }

    private fun wireActions() {
        listOf(history, contactList, favoriteList).forEach { list ->
            list.layoutManager = LinearLayoutManager(this)
            list.setHasFixedSize(true)
            list.itemAnimator = null
        }
        history.adapter = recentAdapter
        contactList.adapter = contactAdapter
        favoriteList.adapter = favoriteAdapter

        numberField.showSoftInputOnFocus = false
        numberField.background = null
        numberField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!namingFromCode) partyName = null
                if (CallBus.phase == "error") CallBus.phase = "idle"
                render()
                scheduleSuggest()
            }
        })
        contactQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = publishContacts()
        })
        backspace.setOnClickListener {
            tap(backspace)
            deleteDigit()
        }
        backspace.setOnLongClickListener {
            if (numberText().isEmpty()) return@setOnLongClickListener false
            tap(backspace)
            clearNumber()
            true
        }
        findViewById<View>(R.id.host).setOnClickListener { editHost() }
        callButton.setOnClickListener {
            tap(callButton)
            ensurePermissions(::placeCall)
        }
        answerButton.setOnClickListener {
            tap(answerButton)
            ensurePermissions(::answerCall)
        }
        declineButton.setOnClickListener {
            tap(declineButton)
            declineCall()
        }
        hangupButton.setOnClickListener {
            tap(hangupButton)
            startService(Intent(this, CallService::class.java).setAction(CallService.ACTION_HANGUP))
        }
        speakerButton.setOnClickListener {
            tap(speakerButton)
            startService(Intent(this, CallService::class.java).setAction(CallService.ACTION_SPEAKER))
        }
        muteButton.setOnClickListener {
            tap(muteButton)
            startService(Intent(this, CallService::class.java).setAction(CallService.ACTION_MUTE))
        }
        holdButton.setOnClickListener {
            tap(holdButton)
            startService(Intent(this, CallService::class.java).setAction(CallService.ACTION_HOLD))
        }
        tabKeypad.setOnClickListener { showPage(Page.KEYPAD, animate = true) }
        tabRecents.setOnClickListener { showPage(Page.RECENTS, animate = true) }
        tabContacts.setOnClickListener { showPage(Page.CONTACTS, animate = true) }
        tabFavorites.setOnClickListener { showPage(Page.FAVORITES, animate = true) }
        filterAll.setOnClickListener { setHistoryFilter("all") }
        filterMissed.setOnClickListener { setHistoryFilter("missed") }
        allowContacts.setOnClickListener {
            contactsPermission.launch(Manifest.permission.READ_CONTACTS)
        }
        callButton.isEnabled = false
        callButton.alpha = 0.38f
    }

    private fun applySystemBars() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night
    }

    private fun buildKeypad() {
        val size = dp(keySizeDp())
        val digitSize = when {
            size >= dp(70) -> 30f
            size >= dp(60) -> 26f
            else -> 22f
        }
        val rows = listOf(
            listOf(KeySpec("1", "", "1"), KeySpec("2", "ABC", "2, A B C"), KeySpec("3", "DEF", "3, D E F")),
            listOf(KeySpec("4", "GHI", "4, G H I"), KeySpec("5", "JKL", "5, J K L"), KeySpec("6", "MNO", "6, M N O")),
            listOf(KeySpec("7", "PQRS", "7, P Q R S"), KeySpec("8", "TUV", "8, T U V"), KeySpec("9", "WXYZ", "9, W X Y Z")),
            listOf(KeySpec("*", "", "Star"), KeySpec("0", "+", "0"), KeySpec("#", "", "Pound")),
        )
        rows.forEach { specs ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            specs.forEach { spec ->
                val cell = layoutInflater.inflate(R.layout.view_key, row, false)
                val face = cell.findViewById<LinearLayout>(R.id.keyFace)
                val digit = cell.findViewById<TextView>(R.id.keyDigit)
                val letters = cell.findViewById<TextView>(R.id.keyLetters)
                face.layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
                digit.text = spec.digit
                digit.textSize = digitSize
                if (spec.letters.isEmpty()) {
                    letters.visibility = View.GONE
                } else {
                    letters.visibility = View.VISIBLE
                    letters.text = spec.letters
                    letters.textSize = if (digitSize >= 30f) 10f else 9f
                }
                face.contentDescription = spec.description
                face.isHapticFeedbackEnabled = true
                face.setOnClickListener {
                    tap(face)
                    insertDigit(spec.digit)
                }
                if (spec.digit == "0") {
                    face.setOnLongClickListener {
                        tap(face)
                        insertDigit("+")
                        true
                    }
                }
                row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            keypad.addView(row)
        }
    }

    private fun showPage(next: Page, animate: Boolean) {
        if (page == next) return
        page = next
        listOf(
            pageKeypad to Page.KEYPAD,
            pageRecents to Page.RECENTS,
            pageContacts to Page.CONTACTS,
            pageFavorites to Page.FAVORITES,
        ).forEach { (view, which) ->
            view.animate().cancel()
            val show = which == next
            if (!animate) {
                view.alpha = 1f
                view.visibility = if (show) View.VISIBLE else View.GONE
            } else if (show) {
                view.alpha = 0f
                view.visibility = View.VISIBLE
                view.animate().alpha(1f).setDuration(180).start()
            } else {
                view.visibility = View.GONE
                view.alpha = 1f
            }
        }
        styleTabs()
        if (next == Page.CONTACTS || next == Page.FAVORITES) ensureContacts(force = false)
    }

    private fun styleTabs() {
        styleTab(tabKeypadIcon, tabKeypadLabel, page == Page.KEYPAD)
        styleTab(tabRecentsIcon, tabRecentsLabel, page == Page.RECENTS)
        styleTab(tabContactsIcon, tabContactsLabel, page == Page.CONTACTS)
        styleTab(tabFavoritesIcon, tabFavoritesLabel, page == Page.FAVORITES, R.drawable.ic_star_filled, R.drawable.ic_star)
    }

    private fun styleTab(
        icon: ImageView,
        label: TextView,
        selected: Boolean,
        selectedIcon: Int? = null,
        idleIcon: Int? = null,
    ) {
        if (selectedIcon != null && idleIcon != null) icon.setImageResource(if (selected) selectedIcon else idleIcon)
        val color = ContextCompat.getColor(this, if (selected) R.color.accent else R.color.text_faint)
        icon.imageTintList = ColorStateList.valueOf(color)
        label.setTextColor(color)
        label.typeface = Typeface.create(if (selected) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    }

    private fun setHistoryFilter(filter: String) {
        if (historyFilter == filter) return
        historyFilter = filter
        styleFilters()
        publishRecents()
        history.alpha = 0.4f
        history.animate().alpha(1f).setDuration(160).start()
    }

    private fun styleFilters() {
        styleChip(filterAll, historyFilter == "all")
        styleChip(filterMissed, historyFilter == "missed")
    }

    private fun styleChip(chip: TextView, selected: Boolean) {
        chip.setBackgroundResource(if (selected) R.drawable.bg_chip_on else R.drawable.bg_chip)
        val pad = dp(14)
        chip.setPadding(pad, 0, pad, 0)
        chip.setTextColor(ContextCompat.getColor(this, if (selected) R.color.accent else R.color.text_muted))
        chip.typeface = Typeface.create(if (selected) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    }

    private fun numberText(): String = numberField.text?.toString().orEmpty()

    private fun onCallScreen(): Boolean = CallBus.phase == "setup" || CallBus.phase == "live" || CallBus.phase == "ended"

    private fun insertDigit(digit: String) {
        if (onCallScreen()) return
        val editable = numberField.text ?: return
        val start = numberField.selectionStart.coerceAtLeast(0)
        val end = numberField.selectionEnd.coerceAtLeast(start)
        if (editable.length - (end - start) >= 32) return
        editable.replace(start, end, digit)
    }

    private fun deleteDigit() {
        if (onCallScreen()) return
        val editable = numberField.text ?: return
        val start = numberField.selectionStart.coerceAtLeast(0)
        val end = numberField.selectionEnd.coerceAtLeast(start)
        if (start != end) editable.delete(start, end)
        else if (start > 0) editable.delete(start - 1, start)
    }

    private fun clearNumber() {
        if (onCallScreen()) return
        numberField.text?.clear()
    }

    private fun setNumber(number: String, name: String?) {
        namingFromCode = true
        partyName = name
        numberField.setText(number)
        numberField.setSelection(numberField.text?.length ?: 0)
        namingFromCode = false
    }

    private fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private fun ensureContacts(force: Boolean) {
        if (!hasContactsPermission()) {
            if (directory.isNotEmpty()) directory = emptyList()
            contactsLoadedAt = 0L
            publishContacts()
            publishFavorites()
            return
        }
        if (!force && directory.isNotEmpty() && SystemClock.elapsedRealtime() - contactsLoadedAt < 60_000L) {
            publishContacts()
            publishFavorites()
            return
        }
        lookup.execute {
            val loaded = ContactsDirectory.load(applicationContext)
            main.post {
                if (isDestroyed) return@post
                directory = loaded
                contactsLoadedAt = SystemClock.elapsedRealtime()
                historySignature = ""
                if (historyReady) showHistory(historyCache)
                publishContacts()
                publishFavorites()
                scheduleSuggest()
                if (onCallScreen()) render() else updateDialAffordance(line)
            }
        }
    }

    private fun scheduleSuggest() {
        val query = numberText()
        val generation = ++suggestGeneration
        if (query.isBlank() || !hasContactsPermission()) {
            showSuggestions(emptyList())
            return
        }
        val snapshot = directory
        lookup.execute {
            val found = ContactsDirectory.search(snapshot, query, suggestionLimit())
            main.post {
                if (isDestroyed || generation != suggestGeneration) return@post
                showSuggestions(found)
            }
        }
    }

    private fun suggestionLimit(): Int = if (resources.configuration.screenHeightDp < 700) 2 else 3

    private fun showSuggestions(found: List<PhoneContact>) {
        val signature = found.joinToString("|") { it.name + it.digits }
        if (signature == suggestionSignature) return
        suggestionSignature = signature
        suggestions.removeAllViews()
        if (found.isEmpty()) {
            suggestions.visibility = View.GONE
            return
        }
        suggestions.visibility = View.VISIBLE
        found.forEach { contact ->
            val row = contactRow(contact, favorites.isFavorite(contact.number), showFavorite = false)
            val view = layoutInflater.inflate(R.layout.item_person, suggestions, false)
            PersonBinder.bind(view, row, ::openPerson, ::callPerson, null)
            suggestions.addView(view)
        }
    }

    private fun openPerson(row: PersonRow) {
        if (onCallScreen()) return
        setNumber(row.number, row.name ?: row.title)
        showPage(Page.KEYPAD, animate = true)
    }

    private fun callPerson(row: PersonRow) {
        if (onCallScreen()) return
        setNumber(row.number, row.name ?: row.title)
        if (host().isEmpty()) {
            showStatus(getString(R.string.set_host), StatusTone.WARN)
            showPage(Page.KEYPAD, animate = true)
            return
        }
        if (line?.ownership == "other") {
            showStatus(getString(R.string.line_busy), StatusTone.WARN)
            return
        }
        if (line?.registered != true) {
            val detail = line?.registrationStatus?.takeIf { it.isNotBlank() }
                ?: getString(if (line == null) R.string.connecting else R.string.not_registered)
            showStatus(detail, if (line == null) StatusTone.MUTED else StatusTone.WARN)
            showPage(Page.KEYPAD, animate = true)
            return
        }
        ensurePermissions(::placeCall)
    }

    private fun toggleFavorite(row: PersonRow) {
        favorites.toggle(row.number, row.name ?: row.title, row.photoUri)
        publishContacts()
        publishFavorites()
        publishRecents()
        suggestionSignature = ""
        scheduleSuggest()
    }

    private fun ensurePermissions(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pending = action
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pending = action
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        action()
    }

    private fun placeCall() {
        val number = numberText().trim()
        if (host().isEmpty()) {
            showStatus(getString(R.string.set_host), StatusTone.WARN)
            return
        }
        if (number.isBlank()) {
            showStatus(getString(R.string.enter_number), StatusTone.WARN)
            return
        }
        CallBus.party = partyName?.takeIf { it.isNotBlank() } ?: number
        CallBus.lineState = "calling"
        CallBus.connectedAt = 0
        CallBus.muted = false
        CallBus.speakerOn = false
        CallBus.held = false
        CallBus.publish("setup", getString(R.string.calling))
        render()
        CallService.start(this, CallService.ACTION_DIAL, hostsForCall(), token(), number, null)
    }

    private fun answerCall() {
        val id = line?.callId ?: return
        CallBus.party = PhoneClient.displayRemote(line?.remote.orEmpty())
        partyName = null
        CallBus.lineState = "calling"
        CallBus.connectedAt = 0
        CallBus.muted = false
        CallBus.speakerOn = false
        CallBus.held = false
        CallBus.publish("setup", getString(R.string.calling))
        render()
        CallService.start(this, CallService.ACTION_ANSWER, hostsForCall(), token(), null, id)
    }

    private fun declineCall() {
        val id = line?.callId ?: return
        val tab = token()
        work.execute {
            val phone = try {
                PhoneClient(hostsForCall(), tab)
            } catch (error: Exception) {
                main.post {
                    if (isDestroyed) return@post
                    val text = error.message ?: getString(R.string.decline_failed)
                    showStatus(text, StatusTone.BAD)
                    if (callVisible == true) callStateView.text = text
                }
                return@execute
            }
            try {
                phone.hangup(id)
            } catch (error: Exception) {
                main.post {
                    if (isDestroyed) return@post
                    val text = error.message ?: getString(R.string.decline_failed)
                    showStatus(text, StatusTone.BAD)
                    if (callVisible == true) callStateView.text = text
                }
            } finally {
                phone.close()
            }
        }
    }

    private fun host(): String {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_HOST, null)?.trim().orEmpty()
    }

    private fun lanHost(): String {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_LAN_HOST, null)?.trim().orEmpty()
    }

    private fun discoveredLan(): List<String> {
        val primary = host()
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_LAN_DISCOVERED, null)
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != primary && PhoneClient.isLanAddress(it) }
    }

    private fun hosts(): List<String> {
        val primary = host()
        if (primary.isEmpty()) return emptyList()
        val extras = buildList {
            lanHost().takeIf { it.isNotEmpty() }?.let { add(it) }
            addAll(discoveredLan())
        }
        return (listOf(primary) + extras).distinct()
    }

    private fun hostsForCall(): List<String> {
        val all = hosts()
        val active = poller?.host
        if (active != null && all.contains(active)) return listOf(active) + all.filter { it != active }
        return all
    }

    private fun rememberLan(addresses: List<String>) {
        val primary = host()
        val lan = addresses.mapNotNull {
            try {
                PhoneClient.cleanHost(it)
            } catch (_: Exception) {
                null
            }
        }.filter { it != primary && PhoneClient.isLanAddress(it) }.distinct()
        if (lan.isEmpty()) return
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_LAN_DISCOVERED, lan.joinToString(",")).apply()
    }

    private fun hostInput(value: String, hint: String): EditText {
        val pad = dp(16)
        return EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(value)
            this.hint = hint
            setSelection(text?.length ?: 0)
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_search)
            setPadding(pad, pad, pad, pad)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_faint))
        }
    }

    private fun hostLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
            textSize = 13f
            setPadding(dp(4), 0, dp(4), dp(6))
        }
    }

    private fun editHost() {
        if (onCallScreen()) return
        val primary = hostInput(host(), getString(R.string.host))
        val lan = hostInput(lanHost(), getString(R.string.lan_host_hint))
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(8), pad, 0)
            addView(hostLabel(getString(R.string.host)))
            addView(primary)
            addView(
                hostLabel(getString(R.string.lan_host)),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(14) },
            )
            addView(lan)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.host)
            .setView(column)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val saved = try {
                    PhoneClient.cleanHost(primary.text?.toString().orEmpty())
                } catch (error: Exception) {
                    showStatus(error.message ?: getString(R.string.set_host), StatusTone.WARN)
                    return@setPositiveButton
                }
                val savedLan = lan.text?.toString().orEmpty().trim().let { value ->
                    if (value.isEmpty()) "" else try {
                        PhoneClient.cleanHost(value)
                    } catch (error: Exception) {
                        showStatus(error.message ?: getString(R.string.set_host), StatusTone.WARN)
                        return@setPositiveButton
                    }
                }
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(KEY_HOST, saved)
                    .putString(KEY_LAN_HOST, savedLan.takeIf { it.isNotEmpty() })
                    .remove(KEY_LAN_DISCOVERED)
                    .apply()
                poller?.close()
                poller = null
                line = null
                showStatus(getString(R.string.connecting), StatusTone.MUTED)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refresh() {
        val targets = hosts()
        if (targets.isEmpty()) {
            main.post {
                if (isDestroyed) return@post
                if (!onCallScreen()) showStatus(getString(R.string.set_host), StatusTone.WARN)
                line = null
                render()
            }
            return
        }
        val tab = token()
        work.execute {
            val phone = try {
                val existing = poller
                if (existing != null && existing.targets == targets) {
                    existing
                } else {
                    existing?.close()
                    PhoneClient(targets, tab).also { poller = it }
                }
            } catch (error: Exception) {
                main.post {
                    if (isDestroyed) return@post
                    if (!onCallScreen()) showStatus(error.message ?: getString(R.string.cannot_reach), StatusTone.BAD)
                }
                return@execute
            }
            val next = try {
                phone.status()
            } catch (error: Exception) {
                main.post {
                    if (isDestroyed) return@post
                    if (!onCallScreen()) showStatus(error.message ?: getString(R.string.cannot_reach), StatusTone.BAD)
                }
                return@execute
            }
            main.post {
                if (isDestroyed) return@post
                rememberLan(next.addresses)
                line = next
                render()
            }
        }
    }

    private fun isIncoming(current: LineStatus?): Boolean {
        if (current == null || onCallScreen()) return false
        return current.state == "ringing" && current.direction == "incoming" && current.ownership != "other"
    }

    private fun render() {
        val current = line
        val calling = onCallScreen()
        val incoming = isIncoming(current)
        setCallVisible(calling || incoming)
        if (!calling && !incoming) {
            val busy = current?.ownership == "other"
            when {
                CallBus.phase == "error" -> showStatus(CallBus.message, StatusTone.BAD)
                busy -> showStatus(getString(R.string.line_busy), StatusTone.WARN)
                current == null -> Unit
                current.registered -> showStatus(getString(R.string.ready), StatusTone.OK)
                else -> showStatus(current.registrationStatus.ifBlank { getString(R.string.not_registered) }, StatusTone.MUTED)
            }
            updateDialAffordance(current)
            if (current != null || host().isEmpty()) showHistory(current?.history.orEmpty())
            setPulsing(false)
            return
        }
        if (CallBus.phase == "ended" && endedAt == 0L) endedAt = SystemClock.elapsedRealtime()
        val remoteNumber = when {
            incoming -> PhoneClient.displayRemote(current?.remote.orEmpty())
            numberText().isNotBlank() -> numberText().trim()
            else -> PhoneClient.displayRemote(current?.remote.orEmpty())
        }
        val contact = ContactsDirectory.find(directory, remoteNumber)
        val title = when {
            incoming -> contact?.name ?: remoteNumber.ifBlank { getString(R.string.unknown) }
            partyName?.isNotBlank() == true -> partyName!!
            contact?.name?.isNotBlank() == true && remoteNumber.isNotBlank() -> contact.name
            CallBus.party.isNotBlank() -> CallBus.party
            else -> remoteNumber.ifBlank { getString(R.string.unknown) }
        }
        peerView.text = title
        val showNumber = remoteNumber.isNotBlank() && !remoteNumber.equals(title, true)
        peerNumber.visibility = if (showNumber) View.VISIBLE else View.GONE
        peerNumber.text = remoteNumber
        callStateView.text = callCaption(incoming)
        callStateView.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    incoming -> R.color.accent
                    CallBus.held -> R.color.status_warn
                    else -> R.color.text_muted
                },
            ),
        )
        PersonBinder.bindAvatar(avatarPhoto, avatar, title, contact?.largePhotoUri ?: contact?.photoUri)
        avatar.contentDescription = title
        val inProgress = CallBus.phase == "setup" || CallBus.phase == "live"
        callControls.visibility = if (inProgress) View.VISIBLE else View.GONE
        hangupButton.visibility = if (inProgress) View.VISIBLE else View.GONE
        incomingActions.visibility = if (incoming) View.VISIBLE else View.GONE
        if (inProgress) {
            styleControl(
                muteButton,
                muteLabel,
                CallBus.muted,
                if (CallBus.muted) R.drawable.ic_mic_off else R.drawable.ic_mic,
                getString(if (CallBus.muted) R.string.unmute else R.string.mute),
            )
            styleControl(
                holdButton,
                holdLabel,
                CallBus.held,
                R.drawable.ic_hold,
                getString(if (CallBus.held) R.string.resume else R.string.hold),
            )
            styleControl(
                speakerButton,
                speakerLabel,
                CallBus.speakerOn,
                R.drawable.ic_speaker,
                getString(if (CallBus.speakerOn) R.string.speaker_off else R.string.speaker),
            )
        }
        setPulsing(incoming || (CallBus.phase == "setup" && !CallBus.held))
    }

    private fun callCaption(incoming: Boolean): String {
        if (CallBus.phase == "ended") return CallBus.message.ifBlank { getString(R.string.call_ended) }
        if (incoming) return getString(R.string.incoming_call)
        val clock = if (CallBus.lineState == "active" && CallBus.connectedAt > 0L) {
            val seconds = ((SystemClock.elapsedRealtime() - CallBus.connectedAt) / 1000).toInt().coerceAtLeast(0)
            "%d:%02d".format(seconds / 60, seconds % 60)
        } else {
            null
        }
        if (CallBus.held) {
            return if (clock == null) getString(R.string.on_hold) else getString(R.string.on_hold_timed, clock)
        }
        if (clock != null) return clock
        return if (CallBus.lineState == "ringing") getString(R.string.ringing) else getString(R.string.calling)
    }

    private fun updateDialAffordance(current: LineStatus?) {
        val typed = numberText().trim()
        val showDelete = typed.isNotEmpty()
        if ((backspace.visibility == View.VISIBLE) != showDelete) {
            backspace.visibility = if (showDelete) View.VISIBLE else View.GONE
        }
        val known = partyName?.takeIf { it.isNotBlank() && !it.equals(typed, true) }
            ?: ContactsDirectory.find(directory, typed)?.name?.takeIf { it.isNotBlank() && !it.equals(typed, true) }
        if (known.isNullOrBlank()) {
            matchName.visibility = View.GONE
        } else {
            matchName.visibility = View.VISIBLE
            matchName.text = known
        }
        val enabled = host().isNotEmpty() && current?.registered == true && typed.isNotBlank() && current.ownership != "other"
        callButton.isEnabled = enabled
        callButton.alpha = if (enabled) 1f else 0.38f
    }

    private fun setCallVisible(show: Boolean) {
        if (callVisible == show) return
        val first = callVisible == null
        callVisible = show
        dialer.animate().cancel()
        callScreen.animate().cancel()
        if (first) {
            callScreen.alpha = 1f
            callScreen.visibility = if (show) View.VISIBLE else View.GONE
            dialer.visibility = if (show) View.GONE else View.VISIBLE
            dialer.alpha = 1f
            return
        }
        if (show) {
            dialer.visibility = View.VISIBLE
            dialer.alpha = 1f
            callScreen.alpha = 0f
            callScreen.visibility = View.VISIBLE
            callScreen.animate().alpha(1f).setDuration(220).withEndAction {
                if (callVisible == true) dialer.visibility = View.GONE
            }.start()
        } else {
            dialer.alpha = 0f
            dialer.visibility = View.VISIBLE
            dialer.animate().alpha(1f).setDuration(220).start()
            callScreen.animate().alpha(0f).setDuration(180).withEndAction {
                if (callVisible != true) {
                    callScreen.visibility = View.GONE
                    callScreen.alpha = 1f
                }
            }.start()
        }
    }

    private fun setPulsing(on: Boolean) {
        if (pulsing == on) return
        pulsing = on
        pulseAnimators.forEach { it.cancel() }
        pulseAnimators.clear()
        if (!on) {
            pulseRing.animate().cancel()
            pulseRing.alpha = 0f
            pulseRing.scaleX = 1f
            pulseRing.scaleY = 1f
            return
        }
        val interpolator = AccelerateDecelerateInterpolator()
        listOf(
            ObjectAnimator.ofFloat(pulseRing, View.SCALE_X, 0.94f, 1.1f),
            ObjectAnimator.ofFloat(pulseRing, View.SCALE_Y, 0.94f, 1.1f),
            ObjectAnimator.ofFloat(pulseRing, View.ALPHA, 0.18f, 0.72f),
        ).forEach { animator ->
            animator.duration = 1100
            animator.repeatMode = ValueAnimator.REVERSE
            animator.repeatCount = ValueAnimator.INFINITE
            animator.interpolator = interpolator
            animator.start()
            pulseAnimators.add(animator)
        }
    }

    private fun styleControl(button: ImageButton, label: TextView, active: Boolean, icon: Int, description: String) {
        val stamp = "$active:$icon"
        if (button.tag == stamp) return
        button.tag = stamp
        button.setImageResource(icon)
        button.setBackgroundResource(if (active) R.drawable.bg_control_on else R.drawable.bg_control)
        button.backgroundTintList = null
        button.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (active) R.color.on_control_on else R.color.text),
        )
        label.setTextColor(ContextCompat.getColor(this, if (active) R.color.text else R.color.text_muted))
        button.contentDescription = description
    }

    private fun showHistory(calls: List<RecentCall>) {
        val signature = calls.joinToString("|") { "${it.startedAt}:${it.outcome}:${it.remote}:${it.duration}" } + "#" + directory.size
        historyCache = calls
        if (!historyReady || signature != historySignature) {
            historyReady = true
            historySignature = signature
            publishRecents()
        }
    }

    private fun publishRecents() {
        val filtered = if (historyFilter == "missed") historyCache.filter { it.outcome == "missed" } else historyCache
        recentAdapter.submit(filtered.map { recentRow(it) })
        recentEmpty.visibility = if (historyReady && filtered.isEmpty()) View.VISIBLE else View.GONE
        recentEmpty.text = getString(if (historyFilter == "missed") R.string.no_missed else R.string.no_recents)
        val missed = historyCache.any { it.outcome == "missed" }
        missedDot.visibility = if (missed) View.VISIBLE else View.GONE
        tabRecents.contentDescription = getString(if (missed) R.string.recents_missed else R.string.recents)
    }

    private fun recentRow(entry: RecentCall): PersonRow {
        val number = PhoneClient.displayRemote(entry.remote)
        val contact = ContactsDirectory.find(directory, number)
        val title = contact?.name ?: number
        val kind = when (entry.outcome) {
            "missed" -> getString(R.string.missed)
            "unanswered" -> getString(R.string.no_answer)
            else -> getString(if (entry.direction == "incoming") R.string.incoming else R.string.outgoing)
        }
        val duration = entry.duration?.takeIf { it > 0 }?.let { "%d:%02d".format(it / 60, it % 60) }
        val whenText = formatWhen(entry.startedAt)
        val subtitle = buildList {
            if (contact != null && !number.equals(title, true)) add(number)
            add(kind)
            if (duration != null) add(duration)
            if (whenText.isNotBlank()) add(whenText)
        }.joinToString(" · ")
        return PersonRow(
            title = title,
            subtitle = subtitle,
            number = number,
            name = contact?.name,
            photoUri = contact?.photoUri,
            missed = entry.outcome == "missed",
            direction = entry.direction,
            favorite = favorites.isFavorite(number),
            showFavorite = true,
        )
    }

    private fun publishContacts() {
        val granted = hasContactsPermission()
        val query = contactQuery.text?.toString().orEmpty().trim()
        val waiting = granted && directory.isEmpty() && contactsLoadedAt == 0L
        val source = when {
            !granted || waiting -> emptyList()
            query.isEmpty() -> directory
            else -> ContactsDirectory.search(directory, query, 80)
        }
        contactAdapter.submit(source.map { contactRow(it, favorites.isFavorite(it.number)) })
        contactsEmpty.visibility = if (!waiting && source.isEmpty()) View.VISIBLE else View.GONE
        contactsEmptyText.text = when {
            !granted -> getString(R.string.contacts_permission_body)
            query.isNotEmpty() -> getString(R.string.no_matches)
            else -> getString(R.string.no_contacts)
        }
        allowContacts.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun publishFavorites() {
        val rows = favorites.list().map { favorite ->
            val contact = ContactsDirectory.find(directory, favorite.number)
            val title = contact?.name ?: favorite.name.ifBlank { favorite.number }
            PersonRow(
                title = title,
                subtitle = favorite.number,
                number = favorite.number,
                name = contact?.name ?: favorite.name.ifBlank { null },
                photoUri = contact?.photoUri ?: favorite.photoUri,
                favorite = true,
                showFavorite = true,
            )
        }
        favoriteAdapter.submit(rows)
        favoritesEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun contactRow(contact: PhoneContact, favorite: Boolean, showFavorite: Boolean = true): PersonRow {
        return PersonRow(
            title = contact.name,
            subtitle = listOfNotNull(contact.label, contact.number).distinct().joinToString(" · "),
            number = contact.number,
            name = contact.name,
            photoUri = contact.photoUri,
            favorite = favorite,
            showFavorite = showFavorite,
        )
    }

    private fun formatWhen(at: Long): String {
        if (at <= 0L) return ""
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = at }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        val flags = if (sameDay) {
            DateUtils.FORMAT_SHOW_TIME
        } else {
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME
        }
        return DateUtils.formatDateTime(this, at, flags)
    }

    private fun showStatus(text: String, tone: StatusTone) {
        statusView.text = text
        val color = when (tone) {
            StatusTone.OK -> R.color.status_ok
            StatusTone.WARN -> R.color.status_warn
            StatusTone.BAD -> R.color.danger
            StatusTone.MUTED -> R.color.text_muted
        }
        statusView.setTextColor(ContextCompat.getColor(this, color))
    }

    private fun tap(view: View) {
        view.animate().cancel()
        view.scaleX = 0.94f
        view.scaleY = 0.94f
        view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun keySizeDp(): Int {
        val height = resources.configuration.screenHeightDp
        return when {
            height < 520 -> 52
            height < 680 -> 62
            else -> 72
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun token(): String {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        return prefs.getString(KEY_TOKEN, null) ?: newToken().also {
            prefs.edit().putString(KEY_TOKEN, it).apply()
        }
    }

    private fun newToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private data class KeySpec(val digit: String, val letters: String, val description: String)

    companion object {
        private const val PREFS = "airfiber"
        private const val KEY_HOST = "host"
        private const val KEY_LAN_HOST = "lan_host"
        private const val KEY_LAN_DISCOVERED = "lan_discovered"
        private const val KEY_TOKEN = "token"
        private const val STATE_PAGE = "page"
        private const val STATE_FILTER = "filter"
    }
}
