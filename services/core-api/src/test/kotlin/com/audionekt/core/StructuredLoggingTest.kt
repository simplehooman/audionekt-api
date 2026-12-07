package com.audionekt.core

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.ActiveProfiles
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals

@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension::class)
class StructuredLoggingTest {
    @Test
    fun `console logs are JSON`(output: CapturedOutput) {
        LoggerFactory.getLogger(javaClass).info("structured-logging-probe")

        val line = output.out.lines().last { it.contains("structured-logging-probe") }
        val json = JsonMapper.builder().build().readTree(line)
        assertEquals("structured-logging-probe", json["message"].asString())
        assertEquals("INFO", json["log"]["level"].asString())
    }
}
