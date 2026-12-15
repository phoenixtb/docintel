package com.docintel.document.filter

import com.docintel.document.BaseIntegrationTest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * InternalAuthFilterTest exercises the filter in isolation; this proves it is registered in
 * the servlet chain of the running application, in front of a real controller.
 */
@AutoConfigureMockMvc
class InternalAuthFilterRegistrationTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc

    private val tenantId = "filter-registration-tenant"

    @Test
    fun `refuses a controller request that carries no internal token`() {
        mockMvc.perform(get("/internal/documents").header("X-Tenant-Id", tenantId))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
    }

    @Test
    fun `refuses a controller request that carries only a user id`() {
        mockMvc.perform(
            get("/internal/documents")
                .header("X-Tenant-Id", tenantId)
                .header("X-User-Id", "user-1")
        )
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
    }

    @Test
    fun `lets a controller request with a valid service token through`() {
        mockMvc.perform(
            get("/internal/documents")
                .header("X-Tenant-Id", tenantId)
                .header("X-Internal-Service-Token", HmacUtils.compute(":$tenantId:", TEST_SECRET))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.content").isArray)
    }

    private companion object {
        /** internal.gateway.secret in src/test/resources/application-test.yml. */
        const val TEST_SECRET = "test-internal-secret"
    }
}
