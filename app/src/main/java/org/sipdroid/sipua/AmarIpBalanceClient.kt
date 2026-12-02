package org.sipdroid.sipua

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Fetches the client account balance from the AmarIP (Semux) web panel API
 * using the active SIP account's username and password.
 */
object AmarIpBalanceClient {

    private const val BASE_URL = "https://amarip.net"
    private const val PREFS = "amarip_balance_prefs"
    private const val KEY_ENABLED = "balance_display_enabled"
    private const val KEY_TOKEN = "jwt_token"
    private const val KEY_TOKEN_USER = "jwt_user"
    private const val KEY_CACHED_USER = "cached_user"
    private const val KEY_CACHED_BALANCE = "cached_balance"
    private const val KEY_CACHED_CURRENCY = "cached_currency"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 5_000

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    data class BalanceInfo(
        val balance: Double,
        val currency: String,
    )

    fun isSupportedAccount(account: SipCallController.SavedAccount?): Boolean {
        if (account == null) return false
        val server = account.server.trim().lowercase(Locale.US)
        return server == "103.170.231.10" ||
            server == "amarip.net" ||
            server.endsWith(".amarip.net") ||
            server == "semux.io" ||
            server.endsWith(".semux.io")
    }

    fun formatBalance(info: BalanceInfo): String {
        val amount = String.format(Locale.US, "%.2f", info.balance)
        val currency = info.currency.ifBlank { "BDT" }.uppercase(Locale.US)
        return if (currency == "BDT") "\u09F3$amount BDT" else "$amount $currency"
    }

    fun loadCached(context: Context, username: String): BalanceInfo? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_CACHED_USER, null) != username) return null
        if (!prefs.contains(KEY_CACHED_BALANCE)) return null
        val balance = java.lang.Double.longBitsToDouble(prefs.getLong(KEY_CACHED_BALANCE, 0L))
        val currency = prefs.getString(KEY_CACHED_CURRENCY, "BDT") ?: "BDT"
        return BalanceInfo(balance, currency)
    }

    fun fetchBalance(context: Context, account: SipCallController.SavedAccount): BalanceInfo? {
        if (!isSupportedAccount(account)) return null
        val username = account.username.trim()
        val password = account.password
        if (username.isEmpty() || password.isEmpty()) return null

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var token = if (prefs.getString(KEY_TOKEN_USER, null) == username) {
            prefs.getString(KEY_TOKEN, null)
        } else {
            null
        }

        if (token.isNullOrBlank()) {
            token = login(username, password) ?: return null
            saveToken(prefs, username, token)
        }

        var clientJson = getClientMe(token)
        if (clientJson == null) {
            // Token may have expired; re-authenticate once.
            token = login(username, password) ?: run {
                prefs.edit().remove(KEY_TOKEN).apply()
                return null
            }
            saveToken(prefs, username, token)
            clientJson = getClientMe(token) ?: return null
        }

        if (!clientJson.has("balance")) return null
        val balance = clientJson.optDouble("balance", Double.NaN)
        if (balance.isNaN()) return null
        val currency = clientJson.optString("currency", "BDT").ifBlank { "BDT" }

        prefs.edit()
            .putString(KEY_CACHED_USER, username)
            .putLong(KEY_CACHED_BALANCE, java.lang.Double.doubleToRawLongBits(balance))
            .putString(KEY_CACHED_CURRENCY, currency)
            .apply()

        return BalanceInfo(balance, currency)
    }

    private fun saveToken(prefs: android.content.SharedPreferences, username: String, token: String) {
        prefs.edit()
            .putString(KEY_TOKEN_USER, username)
            .putString(KEY_TOKEN, token)
            .apply()
    }

    private fun login(username: String, password: String): String? {
        val conn = (URL("$BASE_URL/api/login").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val payload = JSONObject()
                .put("username", username)
                .put("password", password)
                .toString()
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
            if (conn.responseCode !in 200..299) return null
            val body = readBody(conn)
            JSONObject(body).optString("token", "").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun getClientMe(token: String): JSONObject? {
        val conn = (URL("$BASE_URL/api/clients/me").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            JSONObject(readBody(conn))
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = conn.inputStream
        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            return reader.readText()
        }
    }
}
