package com.santa.core.data

import com.santa.domain.Language
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

class LanguageContractTest {
    @Test
    fun `language tags match the backend`() {
        val json = File(System.getProperty("santa.contract"), "protocol.json").readText()
        fun values(name: String): Set<String> {
            // The first match in "messages" is a field list, so look from "enums" on.
            val block = Regex("\"$name\": \\[([^\\]]+)]").find(json, json.indexOf("\"enums\""))!!.groupValues[1]
            return Regex("\"(\\w+)\"").findAll(block).map { it.groupValues[1] }.toSet()
        }
        assertEquals(values("language_preference"), Language.entries.map { it.tag }.toSet())
        assertEquals(values("detected_language"), Language.spoken.map { it.tag }.toSet() + "und")
    }
}
