package com.npdev.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** An app without sign-in has one tenant; a caller that names none belongs to it, and gains nothing else. */
class ExecutionContextNoSignInTenantTest {

    @AfterEach
    void signInAgain() {
        ExecutionContext.useNoSignInTenant(null);
    }

    @Test
    void anUnnamedCallerBelongsToTheHomeTenantWithTheSameActorAndRole() {
        ExecutionContext.useNoSignInTenant(" Dev ");

        ExecutionContext anonymous = ExecutionContext.anonymous();

        assertEquals("dev", anonymous.tenantId());
        assertEquals("anonymous", anonymous.actorId());
        assertEquals(Set.of("USER"), anonymous.roles());
        assertFalse(anonymous.hasActor());
        assertEquals("dev", ExecutionContext.of(null, "alice").tenantId());
        assertEquals("dev", ExecutionContext.of("   ", "alice").tenantId());
        assertEquals("acme", ExecutionContext.of("Acme", "alice").tenantId(), "a named tenant is not changed");
    }

    @Test
    void withSignInAnUnnamedCallerStaysOnTheDefaultSentinel() {
        ExecutionContext.useNoSignInTenant("dev");
        ExecutionContext.useNoSignInTenant("  ");

        assertNull(ExecutionContext.noSignInTenant());
        assertEquals("default", ExecutionContext.anonymous().tenantId());
        assertEquals("default", ExecutionContext.of(null, "alice").tenantId());
    }
}
