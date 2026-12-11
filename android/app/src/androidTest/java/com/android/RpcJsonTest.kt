package com.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RpcJsonTest {
    @Test fun rejectsNonJsonLiteralsBeforeAndroidCoercesThem() {
        for (text in listOf(
            """{"result":{"value":010}}""",
            """{"result":{"value":0x10}}""",
            """{"result":{"value":+1}}""",
            """{"result":{"value":{"amount":'2'}}}""",
            """{"result":{"value":[,]}}""",
        )) {
            assertThrows(text, Exception::class.java) { PocHttp.parseStrictRpcObject(text) }
        }
    }

    @Test fun preservesValidIntegerAndExplicitNull() {
        val value = PocHttp.parseStrictRpcObject("""{"result":{"value":9223372036854775807}}""")
            .getJSONObject("result").get("value")
        assertEquals(Long.MAX_VALUE, value)
        val accounts = PocHttp.parseStrictRpcObject("""{"result":{"value":[null]}}""")
            .getJSONObject("result").getJSONArray("value")
        assertEquals(org.json.JSONObject.NULL, accounts.get(0))
    }
}
