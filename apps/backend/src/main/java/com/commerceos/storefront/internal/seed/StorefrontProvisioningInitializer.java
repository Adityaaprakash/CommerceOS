package com.commerceos.storefront.internal.seed;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.tenancy.TenantProvisionedEvent;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Initializes domain-neutral storefront defaults when a new tenant is provisioned without
 * coupling {@code tenancy} to {@code storefront}.
 */
@Component
public class StorefrontProvisioningInitializer {

    private final StorefrontJdbcRepository storefrontRepository;
    private final AuditRecorder auditRecorder;

    public StorefrontProvisioningInitializer(
            StorefrontJdbcRepository storefrontRepository, AuditRecorder auditRecorder) {
        this.storefrontRepository =
                Objects.requireNonNull(storefrontRepository, "storefrontRepository must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
    }

    @EventListener
    public void onTenantProvisioned(TenantProvisionedEvent event) {
        boolean created = storefrontRepository.ensureInitialStorefrontDefaults(
                event.tenantId(), event.displayName(), event.brandTagline(), event.occurredAt());
        if (created) {
            auditRecorder.recordTenant(new TenantAuditEntry(
                    event.tenantId(),
                    "system:tenant-provisioning",
                    ActorType.SYSTEM,
                    null,
                    "STOREFRONT_INITIALIZED",
                    "storefront:default",
                    AuditResult.SUCCESS,
                    Map.of("presetCode", "EDITORIAL_DEFAULT", "homeSlug", "home"),
                    event.occurredAt(),
                    null));
        }
    }
}
