package com.android

import org.json.JSONArray
import org.json.JSONObject

/** [RpcClient] over the phone's public JSON-RPC node (credential-free). */
class PocRpcClient internal constructor(private val request: suspend (String, JSONArray) -> Any) : PayRpc {
    constructor(url: String) : this({ method, params -> PocHttp.rpc(method, params, url) })

    private val commitment get() = JSONObject().put("commitment", "confirmed")

    private suspend fun call(method: String, params: JSONArray): Any = try {
        request(method, params)
    } catch (e: IllegalStateException) {
        throw RpcException(e.message ?: method)
    }

    override suspend fun accounts(addresses: List<String>): List<RpcAccount?> {
        val r = call("getMultipleAccounts", JSONArray().put(JSONArray(addresses)).put(JSONObject().put("encoding", "base64").put("commitment", "confirmed"))) as JSONObject
        val v = r.getJSONArray("value")
        if (v.length() != addresses.size) {
            throw RpcException("getMultipleAccounts: expected ${addresses.size} entries, got ${v.length()}")
        }
        return List(addresses.size) { i ->
            val entry = v.get(i)
            if (entry === JSONObject.NULL) null else (entry as JSONObject).let { acc ->
                RpcAccount(acc.getString("owner"), android.util.Base64.decode(acc.getJSONArray("data").getString(0), android.util.Base64.DEFAULT))
            }
        }
    }

    override suspend fun tokenBalance(tokenAccount: String): Long {
        val result = call("getTokenAccountBalance", JSONArray().put(tokenAccount).put(commitment)) as JSONObject
        val amount = result.getJSONObject("value").get("amount")
        return (amount as? String)?.takeIf { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' } }
            ?.toLongOrNull() ?: throw RpcException("getTokenAccountBalance: invalid atomic amount")
    }

    /** Native SOL balance (`getBalance`) in lamports from the phone's independent public RPC. */
    override suspend fun solBalanceLamports(address: String): Long {
        val result = call("getBalance", JSONArray().put(address).put(commitment)) as JSONObject
        val lamports = when (val value = result.get("value")) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw RpcException("getBalance: invalid lamports")
        }
        if (lamports < 0L) throw RpcException("getBalance: invalid lamports")
        return lamports
    }

    override suspend fun simulate(tx: ByteArray, watchTokenAccount: String): Simulation {
        val r = call(
            "simulateTransaction",
            JSONArray().put(android.util.Base64.encodeToString(tx, android.util.Base64.NO_WRAP)).put(
                JSONObject().put("encoding", "base64").put("sigVerify", false).put("replaceRecentBlockhash", true).put("commitment", "confirmed")
                    .put("accounts", JSONObject().put("encoding", "jsonParsed").put("addresses", JSONArray().put(watchTokenAccount))),
            ),
        ) as JSONObject
        val v = r.getJSONObject("value")
        if (!v.isNull("err")) return Simulation(v.get("err").toString(), null, v.optLong("unitsConsumed"))
        val accounts = v.optJSONArray("accounts")
        val first = if (accounts == null || accounts.isNull(0)) null else accounts.getJSONObject(0)
        val amount = first?.getJSONObject("data")?.getJSONObject("parsed")?.getJSONObject("info")?.getJSONObject("tokenAmount")?.getString("amount")?.toLong()
        return Simulation(null, amount, v.optLong("unitsConsumed"))
    }

    override suspend fun latestBlockhash(): Pair<String, Long> {
        val v = (call("getLatestBlockhash", JSONArray().put(commitment)) as JSONObject).getJSONObject("value")
        val hash = v.getString("blockhash")
        val last = (v.get("lastValidBlockHeight") as Number).toLong()
        if (SolanaPay.base58Decode(hash)?.size != 32 || last <= 0) throw RpcException("getLatestBlockhash: invalid result")
        return hash to last
    }

    override suspend fun blockHeight(): Long = (call("getBlockHeight", JSONArray().put(commitment)) as Number).toLong()

    override suspend fun send(signedTx: ByteArray): String = call(
        "sendTransaction",
        JSONArray().put(android.util.Base64.encodeToString(signedTx, android.util.Base64.NO_WRAP))
            .put(JSONObject().put("encoding", "base64").put("preflightCommitment", "confirmed").put("maxRetries", 5)),
    ) as String
}
