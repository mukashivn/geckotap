package com.android

import org.json.JSONArray
import org.json.JSONObject

/** [RpcClient] over the phone's public JSON-RPC node (credential-free). */
class PocRpcClient(private val url: String) : RpcClient {
    private val commitment get() = JSONObject().put("commitment", "confirmed")

    private suspend fun call(method: String, params: JSONArray): Any = try {
        PocHttp.rpc(method, params, url)
    } catch (e: IllegalStateException) {
        throw RpcException(e.message ?: method)
    }

    override suspend fun accounts(addresses: List<String>): List<RpcAccount?> {
        val r = call("getMultipleAccounts", JSONArray().put(JSONArray(addresses)).put(JSONObject().put("encoding", "base64").put("commitment", "confirmed"))) as JSONObject
        val v = r.getJSONArray("value")
        return List(v.length()) { i ->
            if (v.isNull(i)) null else v.getJSONObject(i).let { acc ->
                RpcAccount(acc.getString("owner"), android.util.Base64.decode(acc.getJSONArray("data").getString(0), android.util.Base64.DEFAULT))
            }
        }
    }

    override suspend fun tokenBalance(tokenAccount: String): Long =
        (call("getTokenAccountBalance", JSONArray().put(tokenAccount).put(commitment)) as JSONObject)
            .getJSONObject("value").getString("amount").toLong()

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

    override suspend fun blockHeight(): Long = (call("getBlockHeight", JSONArray().put(commitment)) as Number).toLong()

    override suspend fun send(signedTx: ByteArray): String = call(
        "sendTransaction",
        JSONArray().put(android.util.Base64.encodeToString(signedTx, android.util.Base64.NO_WRAP))
            .put(JSONObject().put("encoding", "base64").put("preflightCommitment", "confirmed").put("maxRetries", 5)),
    ) as String
}
