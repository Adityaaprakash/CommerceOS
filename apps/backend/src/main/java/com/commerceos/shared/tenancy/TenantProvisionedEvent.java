package com.commerceos.shared.tenancy;

import java.time.Instant;
import java.util.UUID;

/**
 * Domain-neutral integration event published inside the tenant provisioning transaction
 * so downstream modules (such as {@code storefront}) can initialize safe defaults without
 * reversing the {@code storefront -> tenancy} module dependency DAG.
 */
public record TenantProvisionedEvent(
        UUID tenantId,
        String slug,
        String displayName,
        String supportEmail,
        String legalName,
        String brandTagline,
        Instant occurredAt) {}
