package com.docintel.admin.scheduler

import com.docintel.admin.service.QuotaLimitPublisher
import com.docintel.admin.tenant.TenantContextHolder
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The sweep runs outside any request. Tests connect as a superuser, whom row-level security
 * does not filter, so they cannot show that the sweep reads tenants with the platform role
 * that `admin.tenants`' policies require of the runtime role; this checks that it does.
 */
class QuotaLimitSweepTest {

    @Test
    fun `a sweep reads the tenants as the platform and leaves no context behind`() {
        var roleWhilePublishing: String? = null
        val publisher = mockk<QuotaLimitPublisher> {
            every { publishAll() } answers { roleWhilePublishing = TenantContextHolder.getUserRole(); 2 }
        }

        QuotaLimitSweep(publisher).sweep()

        assertEquals("platform_admin", roleWhilePublishing)
        assertEquals(TenantContextHolder.NO_REQUEST, TenantContextHolder.get())
    }

    @Test
    fun `a sweep that fails to read the tenants is logged and leaves no context behind`() {
        val publisher = mockk<QuotaLimitPublisher> { every { publishAll() } throws IllegalStateException("db down") }

        QuotaLimitSweep(publisher).sweep()

        assertEquals(TenantContextHolder.NO_REQUEST, TenantContextHolder.get())
    }
}
