package com.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Minimal JSON-over-HTTP client for the Phase 0 POC (Worker + Solana JSON-RPC). */
object PocHttp {
    /** Worker on the dev machine, reached through `adb reverse tcp:8787 tcp:8787` (debug only). */
    const val WORKER = "http://127.0.0.1:8787"

    /**
     * Phone RPC: android/poc-rpc.properties (GECKOTAP_*_RPC_URL, debug only) or the public node.
     * Public RPC is fine for phone traffic (the 403 block applies to Worker egress only). The URL may
     * carry an API key: never log it; use [rpcLabel] for display.
     */
    val DEVNET_RPC: String = BuildConfig.DEVNET_RPC_URL.ifBlank { "https://api.devnet.solana.com" }
    val MAINNET_RPC: String = BuildConfig.MAINNET_RPC_URL.ifBlank { "https://api.mainnet-beta.solana.com" }

    fun rpcLabel(url: String): String = when (url) {
        "https://api.devnet.solana.com", "https://api.mainnet-beta.solana.com" -> "public"
        else -> "custom (${java.net.URI(url).host.substringBefore('.')})"
    }

    class HttpException(val status: Int, val body: String) : RuntimeException("HTTP $status: ${body.take(300)}")

    suspend fun post(url: String, body: JSONObject): JSONObject = request("POST", url, body)
    suspend fun get(url: String): JSONObject = request("GET", url, null)

    private suspend fun request(method: String, url: String, body: JSONObject?): JSONObject = withContext(Dispatchers.IO) {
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
            if (code !in 200..299) throw HttpException(code, text)
            JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun rpc(method: String, params: JSONArray, url: String = DEVNET_RPC): Any {
        val j = post(url, JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", params))
        if (j.has("error")) throw IllegalStateException("$method: ${j.getJSONObject("error")}")
        return j.get("result")
    }
}
