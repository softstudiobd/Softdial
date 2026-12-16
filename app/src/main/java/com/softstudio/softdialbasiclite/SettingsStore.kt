package com.softstudio.softdialbasiclite

import android.content.Context

/** One SIP account as typed in Settings. Nothing else is configurable. */
data class AccountSettings(
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = "",
    val transport: String = "UDP",
) {
    val isFilled: Boolean get() = host.isNotEmpty() && username.isNotEmpty()

    /** Host with ":port" appended when a port was set. */
    val hostWithPort: String get() = if (port > 0) "$host:$port" else host
}

/** All app settings: two accounts, outgoing server choice, background toggle. */
object SettingsStore {
    private const val PREFS = "settings"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun account(ctx: Context, server: Int): AccountSettings {
        val p = prefs(ctx)
        val k = "s$server"
        return AccountSettings(
            host = p.getString("${k}_host", "") ?: "",
            port = p.getInt("${k}_port", 0),
            username = p.getString("${k}_user", "") ?: "",
            password = p.getString("${k}_pass", "") ?: "",
            transport = p.getString("${k}_transport", "UDP") ?: "UDP",
        )
    }

    fun saveAccount(ctx: Context, server: Int, a: AccountSettings) {
        val clean = clean(a)
        prefs(ctx).edit()
            .putString("s${server}_host", clean.host)
            .putInt("s${server}_port", clean.port)
            .putString("s${server}_user", clean.username)
            .putString("s${server}_pass", clean.password)
            .putString("s${server}_transport", clean.transport)
            .apply()
    }

    /** Accept "sip:host", "host:5060", "host/path" typed into the host box. */
    private fun clean(a: AccountSettings): AccountSettings {
        var host = a.host.trim()
            .removePrefix("sips:").removePrefix("sip:")
            .substringBefore('/').substringBefore(';').trim()
        var port = a.port
        val colon = host.lastIndexOf(':')
        if (colon > 0) {
            val tail = host.substring(colon + 1).toIntOrNull()
            if (tail != null) {
                if (port == 0) port = tail
                host = host.substring(0, colon)
            }
        }
        return a.copy(
            host = host,
            port = if (port in 1..65535) port else 0,
            username = a.username.trim(),
            transport = a.transport.uppercase().let {
                if (it == "TCP" || it == "TLS") it else "UDP"
            },
        )
    }

    fun outgoingServer(ctx: Context): Int =
        if (prefs(ctx).getInt("outgoing_server", 1) == 2) 2 else 1

    fun setOutgoingServer(ctx: Context, server: Int) {
        prefs(ctx).edit().putInt("outgoing_server", if (server == 2) 2 else 1).apply()
    }

    fun backgroundOn(ctx: Context): Boolean =
        prefs(ctx).getBoolean("background_incoming", false)

    fun setBackgroundOn(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("background_incoming", on).apply()
    }
}
