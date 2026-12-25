package com.finalexec.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** Packs are one set for the whole app: another tenant's administrator may not change them. */
class AppOwnerRuleTest {

    @Test
    void theAdministratorOfTheDefaultTenantOwnsTheApp() {
        assertTrue(AppOwnerRule.allows(Set.of("ADMIN"), DefaultTenant.id(), "ADMIN"));
    }

    @Test
    void theAdministratorOfAnotherTenantDoesNot() {
        assertFalse(AppOwnerRule.allows(Set.of("ADMIN"), "acme", "ADMIN"));
        assertFalse(AppOwnerRule.allows(Set.of("ADMIN"), null, "ADMIN"));
        assertFalse(AppOwnerRule.allows(Set.of("ADMIN"), "  ", "ADMIN"));
    }

    @Test
    void thePlatformSuperUserAlwaysDoes() {
        assertTrue(AppOwnerRule.allows(Set.of("SUPERUSER"), "__system__", "ADMIN"));
        assertTrue(AppOwnerRule.allows(Set.of("SUPERUSER"), "acme", "SUPERUSER"));
    }

    @Test
    void aDefaultTenantPersonWithoutTheRoleDoesNot() {
        assertFalse(AppOwnerRule.allows(Set.of("USER"), DefaultTenant.id(), "ADMIN"));
        assertFalse(AppOwnerRule.allows(Set.of(), DefaultTenant.id(), "ADMIN"));
        assertFalse(AppOwnerRule.allows(null, DefaultTenant.id(), "ADMIN"));
    }
}
