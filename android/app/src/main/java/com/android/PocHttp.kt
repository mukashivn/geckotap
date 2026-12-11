package com.android

import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL

/** Minimal JSON-over-HTTP client for the Phase 0 POC (Worker + Solana JSON-RPC). */
object PocHttp {
    /** Worker base URL per build type: debug = dev machine via `adb reverse` (cleartext allowed only in src/debug); release = production HTTPS. */
    const val WORKER = BuildConfig.WORKER_URL

    /**
     * Phone RPC goes through the Worker proxy (`POST /v1/rpc/:network`): the provider URL/key stays in Worker secrets
     * (FR-026, Constitution V) and the phone no longer depends on public nodes it may not resolve. Methods are allow-listed
     * by the Worker. Verification stays on the phone: the proxy only relays JSON-RPC bytes.
     */
    const val DEVNET_RPC: String = "$WORKER/v1/rpc/devnet"
    const val MAINNET_RPC: String = "$WORKER/v1/rpc/mainnet"

    fun rpcLabel(url: String): String = when (url) {
        DEVNET_RPC, MAINNET_RPC -> "worker proxy"
        "https://api.devnet.solana.com", "https://api.mainnet-beta.solana.com" -> "public"
        else -> "custom (${java.net.URI(url).host.substringBefore('.')})"
    }

    private const val TAG = "GeckoTapNet"
    private fun log(msg: String) { runCatching { android.util.Log.i(TAG, msg) } }
    private fun path(url: String) = runCatching { java.net.URI(url).path }.getOrDefault("?")

    class HttpException(val status: Int, val body: String) : RuntimeException("HTTP $status: ${body.take(300)}")

    suspend fun post(url: String, body: JSONObject): JSONObject = request("POST", url, body)
    suspend fun get(url: String): JSONObject = request("GET", url, null)

    private suspend fun request(method: String, url: String, body: JSONObject?, strictJson: Boolean = false, label: String = ""): JSONObject = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            // Path + status + size + time only: bodies carry addresses and transactions.
            log("$method ${path(url)}$label -> $code ${text.length}B ${ms()}ms" + if (code !in 200..299) " body=${text.take(200)}" else "")
            if (code !in 200..299) throw HttpException(code, text)
            if (strictJson) parseStrictRpcObject(text) else JSONObject(text)
        } catch (e: java.io.IOException) {
            log("$method ${path(url)}$label -> ${e::class.simpleName}: ${e.message} ${ms()}ms")
            throw e
        } finally {
            conn.disconnect()
        }
    }

    /** Validate wire syntax before Android JSONObject can coerce non-JSON literals. */
    internal fun parseStrictRpcObject(text: String): JSONObject {
        JsonReader(StringReader(text)).use { reader ->
            check(reader.peek() == JsonToken.BEGIN_OBJECT) { "Expected a JSON-RPC object" }
            reader.skipValue()
            check(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after JSON-RPC object" }
        }
        return JSONObject(text)
    }

    suspend fun rpc(method: String, params: JSONArray, url: String = DEVNET_RPC): Any {
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params)
        val j = request("POST", url, body, strictJson = method == "getBalance" || method == "getTokenAccountBalance" || method == "getMultipleAccounts", label = " $method")
        if (j.has("error")) {
            log("rpc $method error ${j.optJSONObject("error")?.let { "${it.opt("code")} ${it.optString("message").take(160)}" }}")
            throw IllegalStateException("$method: ${j.getJSONObject("error")}")
        }
        return j.get("result")
    }
}
