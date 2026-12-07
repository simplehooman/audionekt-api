package com.audionekt.core

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

class HealthEndpointTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Test
    fun `health is UP against real Postgres`() {
        mockMvc.get("/actuator/health").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("UP") }
            jsonPath("$.components.db.status") { value("UP") }
        }
    }

    @Test
    fun `only health and info are exposed`() {
        mockMvc.get("/actuator/env").andExpect { status { isNotFound() } }
    }
}
