package com.finalexec.config;

import java.util.Set;

/**
 * Who may change what is one per APP rather than one per tenant (the packs). The platform super user always may.
 * An administrator may only from the app's default tenant ({@code npdev.tenant.default-id}), so a single-tenant
 * app's administrator keeps the screen and another tenant's administrator cannot change everyone's app.
 */
public final class AppOwnerRule {

    private static final String PLATFORM_ROLE = "SUPERUSER";

    private AppOwnerRule() {
    }

    public static boolean allows(Set<String> roles, String tenantId, String administratorRole) {
        if (roles == null) {
            return false;
        }
        if (roles.contains(PLATFORM_ROLE)) {
            return true;
        }
        return roles.contains(administratorRole)
                && tenantId != null && !tenantId.isBlank()
                && DefaultTenant.id().equals(DefaultTenant.orDefault(tenantId));
    }
}
