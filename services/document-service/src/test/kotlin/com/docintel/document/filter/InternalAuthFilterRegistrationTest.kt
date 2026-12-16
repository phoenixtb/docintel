package com.docintel.document.filter

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.support.TestIdentity
import com.docintel.document.support.asGatewayUser
import com.docintel.document.support.TestServices
import com.docintel.document.support.asService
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
        mockMvc.perform(get("/internal/documents").asService(tenantId))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.content").isArray)
    }

    @Test
    fun `lets a controller request with the gateway's identity token through`() {
        mockMvc.perform(get("/internal/documents").asGatewayUser(tenantId))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.content").isArray)
    }

    @Test
    fun `refuses an identity token issued for another service`() {
        val token = TestIdentity.sign(TestIdentity.claims(tenantId = tenantId, audience = listOf("admin-service")))

        mockMvc.perform(get("/internal/documents").header("X-Internal-Identity", token))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
    }

    @Test
    fun `answers a cross-tenant read by the permissions in the token, not by a forged header`() {
        // The tenant_id override needs documents:delete_all; the header claims it, the token does not.
        mockMvc.perform(
            get("/internal/documents")
                .param("tenant_id", "another-tenant")
                .asGatewayUser(tenantId, roles = listOf("documents:r"))
                .header("X-User-Roles", "documents:delete_all")
                .header("X-User-Role", "platform_admin")
        )
            .andExpect(status().isForbidden)
    }

    @Test
    fun `honours a cross-tenant read when the token itself carries the permission`() {
        mockMvc.perform(
            get("/internal/documents")
                .param("tenant_id", "another-tenant")
                .asGatewayUser(tenantId, roles = listOf("documents:r", "documents:delete_all"))
        )
            .andExpect(status().isOk)
    }

    @Test
    fun `refuses a backend this service was given no key for, and a trusted one signing as another`() {
        val stranger = TestServices.sign(TestServices.claims(tenantId, issuer = "rag-service"), key = TestServices.stranger)
        val impostor = TestServices.sign(TestServices.claims(tenantId, issuer = "admin-service"), key = TestServices.dataLoader)

        for (token in listOf(stranger, impostor)) {
            mockMvc.perform(get("/internal/documents").header("X-Internal-Service-Token", token))
                .andExpect(status().isForbidden)
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
        }
    }

    @Test
    fun `a tenant header beside a service token does not move the caller`() {
        mockMvc.perform(
            get("/internal/documents")
                .param("tenant_id", "another-tenant")
                .asService(tenantId)
                .header("X-Tenant-Id", "another-tenant")
        )
            .andExpect(status().isForbidden)
    }

    @Test
    fun `a service caller cannot claim permissions with a header`() {
        mockMvc.perform(
            get("/internal/documents")
                .param("tenant_id", "another-tenant")
                .asService(tenantId)
                .header("X-User-Roles", "documents:delete_all")
        )
            .andExpect(status().isForbidden)
    }
}
