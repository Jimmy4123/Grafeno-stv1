package com.example.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdminAccessPolicyTest {

    @Test
    fun `hasSuperAdminClaim accepts only boolean true`() {
        assertTrue(AdminAccessPolicy.hasSuperAdminClaim(mapOf("superAdmin" to true)))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(null))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(emptyMap()))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(mapOf("superAdmin" to false)))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(mapOf("superAdmin" to "true")))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(mapOf("superAdmin" to 1)))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(mapOf("superAdmin" to null)))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(mapOf("superadmin" to true)))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(mapOf("role" to "super_admin")))
        assertFalse(AdminAccessPolicy.hasSuperAdminClaim(mapOf("email" to "owner@example.com", "email_verified" to true)))
    }

    @Test
    fun `resolveActorLabel prefers trimmed email then uid and never falls back to hardcoded value`() {
        assertEquals(
            "owner@example.com",
            AdminAccessPolicy.resolveActorLabel("  owner@example.com  ", "uid_123"),
        )
        assertEquals(
            "uid_123",
            AdminAccessPolicy.resolveActorLabel("", "  uid_123  "),
        )
        assertEquals(
            "uid_123",
            AdminAccessPolicy.resolveActorLabel(null, "uid_123"),
        )
        assertEquals(
            "",
            AdminAccessPolicy.resolveActorLabel("   ", ""),
        )
        assertEquals(
            "",
            AdminAccessPolicy.resolveActorLabel(null, null),
        )
    }

    @Test
    fun `admin models default actor labels to empty string`() {
        assertEquals("", GlobalEventAnnouncement().createdBy)
        assertEquals("", UserAdminGrant().updatedBy)
        assertEquals("", UserBanRecord().bannedBy)
        val batchItems = AdminBatchCatalogFactory.buildBatchItems(
            categoryFilter = StoreCategory.FRAME,
            count = 1,
            prefix = "",
            priceOverride = null,
            rarityOverride = null,
        )
        assertEquals("", batchItems.first().createdBy)
    }
}
