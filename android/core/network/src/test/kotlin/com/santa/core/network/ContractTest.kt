package com.santa.core.network

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Android half of the contract. backend/tests/test_contract.py runs the same files. */
class ContractTest {
    private val contract = File(System.getProperty("santa.contract"))
    private val description = Json.parseToJsonElement(contract.resolve("protocol.json").readText()).jsonObject
    private val fixtures = contract.resolve("fixtures").listFiles { f -> f.extension == "json" }!!.toList()

    // Strict, unlike production: a field only the backend knows about has to fail here.
    private val strict = Json { encodeDefaults = true }

    private val payloads: Map<String, KSerializer<*>> = mapOf(
        TYPE_USER_TEXT to UserTextPayload.serializer(),
        TYPE_PING to PingPayload.serializer(),
        TYPE_PONG to PongPayload.serializer(),
        TYPE_LANGUAGE to LanguageInfoPayload.serializer(),
        TYPE_DELTA to AssistantTextDeltaPayload.serializer(),
        TYPE_DONE to AssistantDonePayload.serializer(),
        TYPE_ERROR to ErrorPayload.serializer(),
    )

    private fun fields(serializer: KSerializer<*>) =
        serializer.descriptor.let { d -> (0 until d.elementsCount).map(d::getElementName).sorted() }

    @Test
    fun `models declare exactly the fields of the backend models`() {
        assertEquals(PROTOCOL_VERSION, description.getValue("protocol_version").jsonPrimitive.content)
        assertEquals(
            description.getValue("envelope_fields").jsonArray.map { it.jsonPrimitive.content },
            fields(Envelope.serializer()),
        )
        val backend = description.getValue("messages").jsonObject
            .mapValues { (_, names) -> names.jsonArray.map { it.jsonPrimitive.content } }
        assertEquals(backend, payloads.mapValues { (_, serializer) -> fields(serializer) })
    }

    @Test
    fun `fixtures survive a strict round trip`() {
        assertTrue(fixtures.isNotEmpty())
        for (file in fixtures) {
            val raw = strict.parseToJsonElement(file.readText())
            val envelope = strict.decodeFromJsonElement(Envelope.serializer(), raw)
            assertEquals(raw, strict.encodeToJsonElement(Envelope.serializer(), envelope), file.name)
            assertEquals(
                envelope.payload,
                roundTrip(payloads.getValue(envelope.type), envelope.payload),
                file.name,
            )
        }
    }

    private fun <T> roundTrip(serializer: KSerializer<T>, payload: JsonObject) =
        strict.encodeToJsonElement(serializer, strict.decodeFromJsonElement(serializer, payload))

    @Test
    fun `production decoder understands every server message`() {
        for (file in fixtures) {
            val fromClient = file.name.startsWith("user_text") || file.name == "ping.json"
            val message = decodeServerMessage(file.readText())
            if (fromClient) assertNull(message, file.name) else assertNotNull(message, file.name)
        }
    }

    @Test
    fun `constants exist on the backend`() {
        fun values(name: String) = description.getValue("enums").jsonObject.getValue(name).jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(STOP_REASON_TRUNCATED in values("stop_reason"))
        assertTrue(SCRIPT_LATIN in values("script"))
        assertEquals(listOf(REPLY_SCRIPT_MATCH, REPLY_SCRIPT_NATIVE), values("reply_script"))
    }

    @Test
    fun `a Phase 1 server's final message is still understood`() {
        val done = contract.resolve("fixtures/assistant_done.json").readText()
        val old = done.replace(Regex(",\\s*\"reply_language\": \"te\""), "")
        assertTrue("reply_language" !in old)
        assertNull((decodeServerMessage(old) as ServerMessage.Done).payload.replyLanguage)
    }

    @Test
    fun `decoder tolerates unknown fields and ignores junk`() {
        val pong = contract.resolve("fixtures/pong.json").readText()
        assertNotNull(decodeServerMessage(pong.replaceFirst("{", "{\"added_later\": 1,")))
        for (junk in listOf("", "[]", "{}", "nonsense", pong.replace("\"pong\"", "\"tool_call\""))) {
            assertNull(decodeServerMessage(junk))
        }
    }
}
