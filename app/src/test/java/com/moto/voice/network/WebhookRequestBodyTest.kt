package com.moto.voice.network

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.moto.voice.data.ConversationTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.16 — the webhook body carries the conversation as `history` (design
 * `.claude/design-2026-12-22-javis-conversation.md`, section "สัญญาระหว่างแอปกับ n8n").
 */
class WebhookRequestBodyTest {

    private fun body(text: String, history: List<ConversationTurn>): JsonObject =
        JsonParser.parseString(requestBodyJson(text, "api", history)).asJsonObject

    private val coldplay = ConversationTurn("เปิดเพลง coldplay", "youtube_play", "Coldplay", "เปิดเพลงของ Coldplay ค่ะ", true)
    private val hello = ConversationTurn("สวัสดี", "chat", null, "สวัสดีค่ะ", true)

    @Test
    fun noHistoryKeepsTheOldBody() {
        val b = body("ทดสอบระบบ", emptyList())
        assertEquals(setOf("text", "llm"), b.keySet())
        assertEquals("ทดสอบระบบ", b["text"].asString)
        assertEquals("api", b["llm"].asString)
    }

    @Test
    fun historyGoesOutOldestFirstWithContractFields() {
        val items = body("แล้วเพลงไหนของเขาดังสุด", listOf(coldplay, hello))["history"].asJsonArray
        assertEquals(2, items.size())
        val first = items[0].asJsonObject
        assertTrue(setOf("user", "action", "query", "speak", "ok").containsAll(first.keySet()))
        assertTrue(first.keySet().containsAll(setOf("user", "action", "speak", "ok")))
        assertEquals("เปิดเพลง coldplay", first["user"].asString)
        assertEquals("Coldplay", first["query"].asString)
        assertEquals("สวัสดี", items[1].asJsonObject["user"].asString)
    }

    @Test
    fun failedTurnSendsOkFalse() {
        val item = body("ลองใหม่", listOf(coldplay.copy(ok = false)))["history"].asJsonArray[0].asJsonObject
        assertFalse(item["ok"].asBoolean)
    }

    @Test
    fun thaiTextIsNotMangled() {
        val b = body("x", listOf(hello.copy(user = "แล้วเพลงไหนของเขาดังสุด")))
        assertEquals("แล้วเพลงไหนของเขาดังสุด", b["history"].asJsonArray[0].asJsonObject["user"].asString)
    }
}
