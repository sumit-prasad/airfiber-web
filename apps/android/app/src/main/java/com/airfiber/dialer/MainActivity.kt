package com.airfiber.dialer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.ContactsContract
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateFormat
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.security.SecureRandom
import java.util.Date
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private lateinit var dialer: View
    private lateinit var callScreen: View
    private lateinit var statusView: TextView
    private lateinit var numberField: EditText
    private lateinit var contactsButton: Button
    private lateinit var callButton: Button
    private lateinit var recentLabel: TextView
    private lateinit var history: LinearLayout
    private lateinit var avatar: TextView
    private lateinit var peerView: TextView
    private lateinit var callStateView: TextView
    private lateinit var callControls: View
    private lateinit var muteButton: Button
    private lateinit var speakerButton: Button
    private lateinit var hangupButton: Button
    private lateinit var incomingActions: View
    private lateinit var answerButton: Button
    private lateinit var declineButton: Button
    private var line: LineStatus? = null
    private var pending: (() -> Unit)? = null
    private var poller: PhoneClient? = null
    private var partyName: String? = null
    private var namingFromCode = false
    private var endedAt = 0L

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pending
        pending = null
        if (granted) action?.invoke() else statusView.text = "Microphone permission is required to call"
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        pending?.invoke()
        pending = null
    }

    private val contactsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openContacts() else statusView.text = "Contacts permission is required to pick a number"
    }

    private val pickPhone = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val uri = result.data?.data ?: return@registerForActivityResult
        val picked = readContact(uri)
        if (picked == null) {
            statusView.text = "Could not read that contact's number"
            return@registerForActivityResult
        }
        setNumber(picked.first, picked.second)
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
        dialer = findViewById(R.id.dialer)
        callScreen = findViewById(R.id.callScreen)
        statusView = findViewById(R.id.status)
        numberField = findViewById(R.id.number)
        contactsButton = findViewById(R.id.contacts)
        callButton = findViewById(R.id.call)
        recentLabel = findViewById(R.id.recentLabel)
        history = findViewById(R.id.history)
        avatar = findViewById(R.id.avatar)
        peerView = findViewById(R.id.peer)
        callStateView = findViewById(R.id.callState)
        callControls = findViewById(R.id.callControls)
        muteButton = findViewById(R.id.mute)
        speakerButton = findViewById(R.id.speaker)
        hangupButton = findViewById(R.id.hangup)
        incomingActions = findViewById(R.id.incomingActions)
        answerButton = findViewById(R.id.answer)
        declineButton = findViewById(R.id.decline)

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getString(KEY_TOKEN, null) == null) {
            prefs.edit().putString(KEY_TOKEN, newToken()).apply()
        }

        numberField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!namingFromCode) partyName = null
                if (CallBus.phase == "error") CallBus.phase = "idle"
                render()
            }
        })

        listOf(
            R.id.digit1 to "1", R.id.digit2 to "2", R.id.digit3 to "3",
            R.id.digit4 to "4", R.id.digit5 to "5", R.id.digit6 to "6",
            R.id.digit7 to "7", R.id.digit8 to "8", R.id.digit9 to "9",
            R.id.digitStar to "*", R.id.digit0 to "0",
        ).forEach { (id, digit) ->
            findViewById<Button>(id).setOnClickListener { insertDigit(digit) }
        }
        findViewById<Button>(R.id.backspace).setOnClickListener { deleteDigit() }
        contactsButton.setOnClickListener { openContacts() }
        findViewById<Button>(R.id.host).setOnClickListener { editHost() }
        callButton.setOnClickListener { ensurePermissions(::placeCall) }
        answerButton.setOnClickListener { ensurePermissions(::answerCall) }
        declineButton.setOnClickListener { declineCall() }
        hangupButton.setOnClickListener {
            startService(Intent(this, CallService::class.java).setAction(CallService.ACTION_HANGUP))
        }
        speakerButton.setOnClickListener {
            startService(Intent(this, CallService::class.java).setAction(CallService.ACTION_SPEAKER))
        }
        muteButton.setOnClickListener {
            startService(Intent(this, CallService::class.java).setAction(CallService.ACTION_MUTE))
        }
    }

    override fun onStart() {
        super.onStart()
        CallBus.listener = { render() }
        main.post(poll)
        main.post(tick)
        render()
    }

    override fun onStop() {
        CallBus.listener = null
        main.removeCallbacks(poll)
        main.removeCallbacks(tick)
        super.onStop()
    }

    override fun onDestroy() {
        work.shutdownNow()
        poller?.close()
        super.onDestroy()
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

    private fun setNumber(number: String, name: String?) {
        namingFromCode = true
        partyName = name
        numberField.setText(number)
        numberField.setSelection(numberField.text?.length ?: 0)
        namingFromCode = false
    }

    private fun openContacts() {
        if (onCallScreen()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            contactsPermission.launch(Manifest.permission.READ_CONTACTS)
            return
        }
        try {
            pickPhone.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI))
        } catch (_: android.content.ActivityNotFoundException) {
            statusView.text = "No contacts app is available"
        }
    }

    private fun readContact(uri: Uri): Pair<String, String?>? {
        return try {
            contentResolver.query(
                uri,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val numberIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (numberIndex < 0) return null
                val number = cursor.getString(numberIndex)?.trim()?.ifEmpty { null } ?: return null
                val nameIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val name = if (nameIndex < 0) null else cursor.getString(nameIndex)?.trim()?.ifEmpty { null }
                number to name
            }
        } catch (_: SecurityException) {
            null
        }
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
            statusView.text = "Set the host"
            return
        }
        if (number.isBlank()) {
            statusView.text = "Enter a phone number"
            return
        }
        CallBus.party = partyName?.takeIf { it.isNotBlank() } ?: number
        CallBus.lineState = "calling"
        CallBus.connectedAt = 0
        CallBus.muted = false
        CallBus.speakerOn = false
        CallBus.publish("setup", "Calling")
        render()
        CallService.start(this, CallService.ACTION_DIAL, host(), token(), number, null)
    }

    private fun answerCall() {
        val id = line?.callId ?: return
        CallBus.party = PhoneClient.displayRemote(line?.remote.orEmpty())
        partyName = null
        CallBus.lineState = "calling"
        CallBus.connectedAt = 0
        CallBus.muted = false
        CallBus.speakerOn = false
        CallBus.publish("setup", "Answering")
        render()
        CallService.start(this, CallService.ACTION_ANSWER, host(), token(), null, id)
    }

    private fun declineCall() {
        val id = line?.callId ?: return
        val tab = token()
        work.execute {
            val phone = try {
                PhoneClient(host(), tab)
            } catch (error: Exception) {
                main.post { statusView.text = error.message ?: "Decline failed" }
                return@execute
            }
            try {
                phone.hangup(id)
            } catch (error: Exception) {
                main.post { statusView.text = error.message ?: "Decline failed" }
            } finally {
                phone.close()
            }
        }
    }

    private fun host(): String {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_HOST, null)?.trim().orEmpty()
    }

    private fun editHost() {
        if (onCallScreen()) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(host())
            hint = getString(R.string.host)
            setSelection(text?.length ?: 0)
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.host)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val saved = try {
                    PhoneClient.cleanHost(input.text?.toString().orEmpty())
                } catch (error: Exception) {
                    statusView.text = error.message ?: "Enter the host"
                    return@setPositiveButton
                }
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_HOST, saved).apply()
                poller?.close()
                poller = null
                line = null
                statusView.text = "Connecting…"
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refresh() {
        val address = host()
        if (address.isEmpty()) {
            main.post {
                if (!onCallScreen()) statusView.text = "Set the host"
                line = null
                render()
            }
            return
        }
        val tab = token()
        work.execute {
            val phone = try {
                val existing = poller
                if (existing != null && existing.host == PhoneClient.cleanHost(address)) {
                    existing
                } else {
                    existing?.close()
                    PhoneClient(address, tab).also { poller = it }
                }
            } catch (error: Exception) {
                main.post {
                    if (!onCallScreen()) statusView.text = error.message ?: "Cannot reach the host"
                }
                return@execute
            }
            val next = try {
                phone.status()
            } catch (error: Exception) {
                main.post {
                    if (!onCallScreen()) statusView.text = error.message ?: "Cannot reach the host"
                }
                return@execute
            }
            main.post {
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
        val busy = current?.ownership == "other"
        val showCall = calling || incoming
        dialer.visibility = if (showCall) View.GONE else View.VISIBLE
        callScreen.visibility = if (showCall) View.VISIBLE else View.GONE
        if (!showCall) {
            statusView.text = when {
                CallBus.phase == "error" -> CallBus.message
                busy -> "Line busy"
                current == null -> statusView.text
                current.registered -> "Ready"
                else -> current.registrationStatus.ifBlank { "Not registered" }
            }
            callButton.isEnabled = host().isNotEmpty() && current?.registered == true && numberText().isNotBlank() && !busy
            showHistory(current?.history.orEmpty())
            return
        }
        if (CallBus.phase == "ended" && endedAt == 0L) endedAt = SystemClock.elapsedRealtime()
        val title = when {
            incoming -> PhoneClient.displayRemote(current?.remote.orEmpty())
            partyName?.isNotBlank() == true -> partyName!!
            CallBus.party.isNotBlank() -> CallBus.party
            else -> numberText().ifBlank { "Unknown" }
        }
        peerView.text = title
        avatar.text = title.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
        callStateView.text = callCaption(incoming)
        val inProgress = CallBus.phase == "setup" || CallBus.phase == "live"
        callControls.visibility = if (inProgress) View.VISIBLE else View.GONE
        hangupButton.visibility = if (inProgress) View.VISIBLE else View.GONE
        incomingActions.visibility = if (incoming) View.VISIBLE else View.GONE
        muteButton.text = if (CallBus.muted) "Muted" else "Mute"
        speakerButton.text = if (CallBus.speakerOn) "Speaker on" else "Speaker"
    }

    private fun callCaption(incoming: Boolean): String {
        if (CallBus.phase == "ended") return CallBus.message.ifBlank { "Call ended" }
        if (incoming) return "Incoming call"
        if (CallBus.lineState == "active" && CallBus.connectedAt > 0L) {
            val seconds = ((SystemClock.elapsedRealtime() - CallBus.connectedAt) / 1000).toInt().coerceAtLeast(0)
            return "%d:%02d".format(seconds / 60, seconds % 60)
        }
        return if (CallBus.lineState == "ringing") "Ringing" else "Calling"
    }

    private fun showHistory(calls: List<RecentCall>) {
        val shown = calls.take(8)
        val signature = shown.joinToString("|") { "${it.startedAt}:${it.outcome}:${it.remote}:${it.duration}" }
        if (history.tag == signature) return
        history.tag = signature
        history.removeAllViews()
        recentLabel.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
        shown.forEach { entry -> history.addView(historyRow(entry)) }
    }

    private fun historyRow(entry: RecentCall): TextView {
        val number = PhoneClient.displayRemote(entry.remote)
        val whenText = if (entry.startedAt > 0) DateFormat.getTimeFormat(this).format(Date(entry.startedAt)) else ""
        val detail = when (entry.outcome) {
            "missed" -> "Missed"
            "unanswered" -> "No answer"
            else -> {
                val duration = entry.duration
                when {
                    duration != null && duration > 0 -> "%d:%02d".format(duration / 60, duration % 60)
                    entry.direction == "incoming" -> "Incoming"
                    else -> "Outgoing"
                }
            }
        }
        return TextView(this).apply {
            text = listOf(number, detail, whenText).filter { it.isNotBlank() }.joinToString("  ·  ")
            setTextColor(if (entry.outcome == "missed") 0xFFE7B2B2.toInt() else 0xFFF4F7F5.toInt())
            textSize = 16f
            setPadding(0, 28, 0, 28)
            setOnClickListener { setNumber(number, null) }
        }
    }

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

    companion object {
        private const val PREFS = "airfiber"
        private const val KEY_HOST = "host"
        private const val KEY_TOKEN = "token"
    }
}
