package com.santa.core.data

import com.santa.domain.Language
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

class LanguageContractTest {
    @Test
    fun `language tags match the backend`() {
        val json = File(System.getProperty("santa.contract"), "protocol.json").readText()
        val block = Regex("\"language_preference\": \\[([^\\]]+)]").find(json)!!.groupValues[1]
        val backend = Regex("\"(\\w+)\"").findAll(block).map { it.groupValues[1] }.toSet()
        assertEquals(backend, Language.entries.map { it.tag }.toSet())
    }
}
