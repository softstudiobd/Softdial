package com.softstudio.softdialbasiclite

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The whole main UI, built with plain Android views:
 * Dial / Recents / Contacts / Settings. Fixed light look, nothing
 * to customise.
 */
class MainActivity : Activity() {

    private lateinit var content: FrameLayout
    private val pages = mutableMapOf<String, View>()
    private val tabButtons = mutableMapOf<String, Button>()
    private var currentTab = "Dial"

    // Dial page
    private lateinit var statusLine1: TextView
    private lateinit var statusLine2: TextView
    private lateinit var serverChoiceButton: Button
    private lateinit var numberView: TextView
    private var dialNumber = ""

    // Recents page
    private lateinit var recentsList: ListView
    private var recents: List<RecentEntry> = emptyList()

    // Contacts page
    private lateinit var contactsList: ListView
    private lateinit var contactsSearch: EditText
    private var contacts: List<Pair<String, String>> = emptyList()
    private var contactsLoaded = false

    // Settings page
    private val hostFields = mutableMapOf<Int, EditText>()
    private val portFields = mutableMapOf<Int, EditText>()
    private val userFields = mutableMapOf<Int, EditText>()
    private val passFields = mutableMapOf<Int, EditText>()
    private val transportSpinners = mutableMapOf<Int, Spinner>()
    private lateinit var outgoingSpinner: Spinner
    private lateinit var backgroundSwitch: Switch

    private val uiListener: () -> Unit = { runOnUiThread { refreshStatus() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SipManager.init(this)
        title = "Soft Dial"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(238, 238, 238))
        }
        for (tab in listOf("Dial", "Recents", "Contacts", "Settings")) {
            val button = Button(this).apply {
                text = tab
                setOnClickListener { showTab(tab) }
            }
            tabButtons[tab] = button
            tabBar.addView(button, LinearLayout.LayoutParams(0, -2, 1f))
        }
        root.addView(tabBar)
        setContentView(root)

        pages["Dial"] = buildDialPage()
        pages["Recents"] = buildRecentsPage()
        pages["Contacts"] = buildContactsPage()
        pages["Settings"] = buildSettingsPage()
        showTab("Dial")
        requestBasicPermissions()
    }

    override fun onStart() {
        super.onStart()
        SipManager.addUiListener(uiListener)
        SipManager.foregroundStarted()
        refreshStatus()
        if (currentTab == "Recents") refreshRecents()
    }

    override fun onStop() {
        SipManager.removeUiListener(uiListener)
        SipManager.foregroundStopped()
        super.onStop()
    }

    private fun showTab(tab: String) {
        currentTab = tab
        content.removeAllViews()
        content.addView(pages.getValue(tab))
        for ((name, button) in tabButtons) {
            button.setTypeface(null, if (name == tab) Typeface.BOLD else Typeface.NORMAL)
            button.setTextColor(if (name == tab) Color.rgb(21, 101, 192) else Color.DKGRAY)
        }
        when (tab) {
            "Dial" -> refreshStatus()
            "Recents" -> refreshRecents()
            "Contacts" -> loadContactsIfNeeded()
            "Settings" -> fillSettingsFields()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 16f, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.DKGRAY)
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    // ---- Dial -----------------------------------------------------------

    private fun buildDialPage(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        statusLine1 = label("", 15f)
        statusLine2 = label("", 15f)
        page.addView(statusLine1)
        page.addView(statusLine2)

        serverChoiceButton = Button(this).apply {
            setOnClickListener {
                val next = if (SettingsStore.outgoingServer(this@MainActivity) == 1) 2 else 1
                SettingsStore.setOutgoingServer(this@MainActivity, next)
                refreshStatus()
            }
        }
        page.addView(serverChoiceButton)

        numberView = TextView(this).apply {
            textSize = 32f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            minHeight = dp(56)
        }
        page.addView(numberView)

        val keys = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("*", "0", "#"),
        )
        for (row in keys) {
            val rowLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (key in row) {
                val button = Button(this).apply {
                    text = key
                    textSize = 24f
                    setOnClickListener {
                        dialNumber += key
                        numberView.text = dialNumber
                    }
                    if (key == "0") {
                        setOnLongClickListener {
                            dialNumber += "+"
                            numberView.text = dialNumber
                            true
                        }
                    }
                }
                rowLayout.addView(button, LinearLayout.LayoutParams(0, dp(64), 1f))
            }
            page.addView(rowLayout)
        }

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val backspace = Button(this).apply {
            text = "⌫"
            textSize = 22f
            setOnClickListener {
                if (dialNumber.isNotEmpty()) {
                    dialNumber = dialNumber.dropLast(1)
                    numberView.text = dialNumber
                }
            }
            setOnLongClickListener {
                dialNumber = ""
                numberView.text = ""
                true
            }
        }
        val callButton = Button(this).apply {
            text = "Call"
            textSize = 20f
            setBackgroundColor(Color.rgb(46, 125, 50))
            setTextColor(Color.WHITE)
            setOnClickListener { placeCall(dialNumber) }
        }
        actionRow.addView(backspace, LinearLayout.LayoutParams(0, dp(64), 1f))
        actionRow.addView(callButton, LinearLayout.LayoutParams(0, dp(64), 2f))
        page.addView(actionRow)
        return page
    }

    private fun refreshStatus() {
        if (!::statusLine1.isInitialized) return
        statusLine1.text = statusText(1)
        statusLine1.setTextColor(statusColor(SipManager.regState(1)))
        statusLine2.text = statusText(2)
        statusLine2.setTextColor(statusColor(SipManager.regState(2)))
        serverChoiceButton.text =
            "Outgoing: Server ${SettingsStore.outgoingServer(this)} (tap to change)"
    }

    private fun statusText(server: Int): String =
        "● Server $server: ${SipManager.regText(SipManager.regState(server))}"

    private fun statusColor(state: RegState): Int = when (state) {
        RegState.REGISTERED -> Color.rgb(46, 125, 50)
        RegState.REGISTERING -> Color.rgb(239, 140, 0)
        RegState.FAILED -> Color.rgb(198, 40, 40)
        else -> Color.GRAY
    }

    private fun placeCall(number: String) {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            toast("Microphone permission is needed for calls")
            return
        }
        val error = SipManager.startCall(number)
        if (error != null) toast(error)
    }

    // ---- Recents ----------------------------------------------------------

    private fun buildRecentsPage(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        page.addView(label("Recents", 20f, bold = true))
        recentsList = ListView(this)
        recentsList.setOnItemClickListener { _, _, position, _ ->
            recents.getOrNull(position)?.let { placeCall(it.number) }
        }
        recentsList.setOnItemLongClickListener { _, _, position, _ ->
            val entry = recents.getOrNull(position) ?: return@setOnItemLongClickListener true
            AlertDialog.Builder(this)
                .setMessage("Delete this entry?\n${entry.number}")
                .setPositiveButton("Delete") { _, _ ->
                    RecentsStore.delete(this, entry)
                    refreshRecents()
                }
                .setNegativeButton("Cancel", null)
                .show()
            true
        }
        page.addView(recentsList, LinearLayout.LayoutParams(-1, 0, 1f))
        page.addView(Button(this).apply {
            text = "Clear all"
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("Delete all call history?")
                    .setPositiveButton("Clear all") { _, _ ->
                        RecentsStore.clear(this@MainActivity)
                        refreshRecents()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })
        return page
    }

    private fun refreshRecents() {
        if (!::recentsList.isInitialized) return
        recents = RecentsStore.load(this)
        val format = SimpleDateFormat("dd MMM, HH:mm", Locale.US)
        val lines = recents.map { entry ->
            val kind = when (entry.type) {
                "OUT" -> "Outgoing"
                "IN" -> "Incoming"
                else -> "Missed"
            }
            val duration = if (entry.durationSec > 0) {
                " · ${entry.durationSec / 60}:${"%02d".format(entry.durationSec % 60)}"
            } else {
                ""
            }
            "${entry.number}\n$kind · Server ${entry.server} · " +
                "${format.format(Date(entry.timeMs))}$duration"
        }
        recentsList.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, lines)
    }

    // ---- Contacts -----------------------------------------------------------

    private fun buildContactsPage(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        page.addView(label("Contacts", 20f, bold = true))
        contactsSearch = EditText(this).apply {
            hint = "Search name or number"
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = showContacts(s?.toString() ?: "")
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }
        page.addView(contactsSearch)
        contactsList = ListView(this)
        contactsList.setOnItemClickListener { _, _, position, _ ->
            val shown = filteredContacts(contactsSearch.text.toString())
            shown.getOrNull(position)?.let { placeCall(it.second) }
        }
        page.addView(contactsList, LinearLayout.LayoutParams(-1, 0, 1f))
        return page
    }

    private fun loadContactsIfNeeded() {
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 2)
            showContacts("")
            return
        }
        if (contactsLoaded) {
            showContacts(contactsSearch.text.toString())
            return
        }
        Thread {
            val loaded = mutableListOf<Pair<String, String>>()
            try {
                contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER
                    ),
                    null, null,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0) ?: continue
                        val number = cursor.getString(1) ?: continue
                        loaded.add(name to number)
                    }
                }
            } catch (_: Throwable) {
            }
            runOnUiThread {
                contacts = loaded
                contactsLoaded = true
                if (currentTab == "Contacts") showContacts(contactsSearch.text.toString())
            }
        }.start()
    }

    private fun filteredContacts(query: String): List<Pair<String, String>> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return contacts
        return contacts.filter { it.first.lowercase().contains(q) || it.second.contains(q) }
    }

    private fun showContacts(query: String) {
        if (!::contactsList.isInitialized) return
        val lines = filteredContacts(query).map { "${it.first}\n${it.second}" }
        contactsList.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, lines)
    }

    // ---- Settings -----------------------------------------------------------

    private fun buildSettingsPage(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        column.addView(label("Settings", 20f, bold = true))
        for (server in 1..2) {
            column.addView(label("Server $server account", 17f, bold = true).apply {
                setPadding(0, dp(16), 0, dp(4))
            })
            hostFields[server] = field(column, "Host / domain (e.g. sip.example.com)")
            portFields[server] = field(column, "Port (blank = default)").apply {
                inputType = InputType.TYPE_CLASS_NUMBER
            }
            userFields[server] = field(column, "Username")
            passFields[server] = field(column, "Password").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            column.addView(label("Transport"))
            val spinner = Spinner(this)
            spinner.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item,
                listOf("UDP", "TCP", "TLS")
            )
            transportSpinners[server] = spinner
            column.addView(spinner)
        }

        column.addView(label("Outgoing calls use", 17f, bold = true).apply {
            setPadding(0, dp(20), 0, dp(4))
        })
        outgoingSpinner = Spinner(this)
        outgoingSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Server 1", "Server 2")
        )
        column.addView(outgoingSpinner)

        backgroundSwitch = Switch(this).apply {
            text = "Background incoming"
            textSize = 16f
            setPadding(0, dp(20), 0, dp(4))
        }
        column.addView(backgroundSwitch)
        column.addView(label(
            "ON: stays registered in the background, incoming calls ring " +
                "even when the app is closed (also after reboot).\n" +
                "OFF: nothing runs in the background; registration only " +
                "while the app is open.",
            13f
        ))

        column.addView(Button(this).apply {
            text = "Save"
            setOnClickListener { saveSettings() }
        })

        if (Build.VERSION.SDK_INT >= 34) {
            column.addView(Button(this).apply {
                text = "Allow full-screen incoming calls"
                setOnClickListener {
                    val manager = getSystemService(NotificationManager::class.java)
                    if (manager != null && !manager.canUseFullScreenIntent()) {
                        try {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        } catch (_: Throwable) {
                            toast("Open system Settings > Apps > Soft Dial")
                        }
                    } else {
                        toast("Already allowed")
                    }
                }
            })
        }

        column.addView(label("About", 17f, bold = true).apply {
            setPadding(0, dp(20), 0, dp(4))
        })
        column.addView(label("Soft Dial 1.0.18\nBasic SIP voice calls on two servers.", 14f))
        return ScrollView(this).apply { addView(column) }
    }

    private fun field(parent: ViewGroup, hint: String): EditText {
        val edit = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT
        }
        parent.addView(edit)
        return edit
    }

    private fun fillSettingsFields() {
        for (server in 1..2) {
            val account = SettingsStore.account(this, server)
            hostFields[server]?.setText(account.host)
            portFields[server]?.setText(if (account.port > 0) account.port.toString() else "")
            userFields[server]?.setText(account.username)
            passFields[server]?.setText(account.password)
            transportSpinners[server]?.setSelection(
                when (account.transport) {
                    "TCP" -> 1
                    "TLS" -> 2
                    else -> 0
                }
            )
        }
        outgoingSpinner.setSelection(SettingsStore.outgoingServer(this) - 1)
        backgroundSwitch.isChecked = SettingsStore.backgroundOn(this)
    }

    private fun saveSettings() {
        for (server in 1..2) {
            SettingsStore.saveAccount(
                this, server,
                AccountSettings(
                    host = hostFields[server]?.text?.toString() ?: "",
                    port = portFields[server]?.text?.toString()?.toIntOrNull() ?: 0,
                    username = userFields[server]?.text?.toString() ?: "",
                    password = passFields[server]?.text?.toString() ?: "",
                    transport = transportSpinners[server]?.selectedItem?.toString() ?: "UDP",
                )
            )
        }
        SettingsStore.setOutgoingServer(this, outgoingSpinner.selectedItemPosition + 1)
        SipManager.applySettings()
        SipManager.setBackgroundOn(backgroundSwitch.isChecked)
        toast("Saved")
        refreshStatus()
    }

    // ---- permissions ---------------------------------------------------------

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun requestBasicPermissions() {
        val wanted = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            wanted.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2 && currentTab == "Contacts") loadContactsIfNeeded()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
