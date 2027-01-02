package com.commerceos.platformops.application;

import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.ReleaseReservationCommand;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationResult;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.orders.application.OrderPlacementPort;
import com.commerceos.orders.application.OrderPlacementPort.CreateOrderCommand;
import com.commerceos.orders.application.OrderPlacementPort.CreatedOrderDraft;
import com.commerceos.orders.application.OrderPlacementPort.FinalizeOrderCommand;
import com.commerceos.orders.application.OrderPlacementPort.OrderLineSnapshotInput;
import com.commerceos.payments.application.TestPaymentInitiationPort;
import com.commerceos.payments.application.TestPaymentInitiationPort.ConnectionReadinessSummary;
import com.commerceos.payments.application.TestPaymentInitiationPort.TestPaymentOutcome;
import com.commerceos.payments.domain.PaymentConnectionValidationStatus;
import com.commerceos.platformops.application.MerchantOnboardingDtos.EligibleTestVariantView;
import com.commerceos.platformops.application.MerchantOnboardingDtos.LastTestOrderView;
import com.commerceos.platformops.application.MerchantOnboardingDtos.MerchantOnboardingReadinessResponse;
import com.commerceos.platformops.application.MerchantOnboardingDtos.OnboardingChecklistItem;
import com.commerceos.platformops.application.MerchantOnboardingDtos.PublishStorefrontRequest;
import com.commerceos.platformops.application.MerchantOnboardingDtos.RunTestCheckoutRequest;
import com.commerceos.platformops.application.MerchantOnboardingDtos.StorefrontPublicationResponse;
import com.commerceos.platformops.application.MerchantOnboardingDtos.TestCheckoutResultResponse;
import com.commerceos.platformops.application.MerchantOnboardingDtos.TrialSubscriptionView;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authoritative merchant onboarding readiness aggregator and isolated TEST-mode checkout runner.
 * Reuses existing {@link OrderPlacementPort}, {@link InventoryReservationPort}, and strictly
 * TEST-mode {@link TestPaymentInitiationPort} with immediate temporary hold release so zero
 * commercial metrics, invoices, notifications, shipments, or sellable stock are affected.
 */
@Service
public class MerchantOnboardingService {

    private static final String PUBLICATION_GATE_READY = "READY_TO_PUBLISH";
    private static final String PUBLICATION_GATE_SUBSCRIPTION_REQUIRED = "SUBSCRIPTION_ENTITLEMENT_REQUIRED";
    private static final String REAL_RAZORPAY_GATE = "REAL_RAZORPAY_TEST_VERIFICATION_PENDING";
    private static final String REAL_SHIPROCKET_GATE = "REAL_SHIPROCKET_VERIFICATION_PENDING";
    private static final HexFormat HEX = HexFormat.of();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final TenantDirectory tenantDirectory;
    private final EntitlementChecker entitlementChecker;
    private final JdbcClient jdbcClient;
    private final JsonMapper jsonMapper;
    private final OrderPlacementPort orderPlacementPort;
    private final InventoryReservationPort inventoryReservationPort;
    private final TestPaymentInitiationPort testPaymentPort;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public MerchantOnboardingService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            TenantDirectory tenantDirectory,
            EntitlementChecker entitlementChecker,
            JdbcClient jdbcClient,
            JsonMapper jsonMapper,
            OrderPlacementPort orderPlacementPort,
            InventoryReservationPort inventoryReservationPort,
            TestPaymentInitiationPort testPaymentPort,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.orderPlacementPort = Objects.requireNonNull(orderPlacementPort, "orderPlacementPort must not be null");
        this.inventoryReservationPort =
                Objects.requireNonNull(inventoryReservationPort, "inventoryReservationPort must not be null");
        this.testPaymentPort = Objects.requireNonNull(testPaymentPort, "testPaymentPort must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public MerchantOnboardingReadinessResponse getReadiness(AuthenticatedActor actor, UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        Optional<ConnectionReadinessSummary> testConnOpt = testPaymentPort.findTestConnectionSummary(tenantId);
        boolean liveVerified = testPaymentPort.hasVerifiedLiveConnection(tenantId);
        boolean ownerMfaDone = actor != null && actor.mfaEnabled();
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> assembleReadiness(tenantId, testConnOpt.orElse(null), liveVerified, ownerMfaDone));
    }

    private MerchantOnboardingReadinessResponse assembleReadiness(
            UUID tenantId, ConnectionReadinessSummary testConn, boolean liveVerified, boolean ownerMfaDone) {
        TenantReadinessRow tenant = loadTenantSettings(tenantId);
        Optional<TenantDomainRecord> primaryDomain = tenantDirectory.findPrimaryVerifiedDomain(tenantId);
        String primaryHost =
                primaryDomain.map(TenantDomainRecord::normalizedHost).orElse(null);
        long activeTaxRules =
                countRows("SELECT count(*) FROM public.tax_rules WHERE tenant_id = :t AND status = 'ACTIVE'", tenantId);
        long publishedProducts = countRows("""
                SELECT count(DISTINCT p.id)
                FROM public.products p
                JOIN public.product_variants pv ON pv.tenant_id = p.tenant_id AND pv.product_id = p.id
                WHERE p.tenant_id = :t AND p.status = 'PUBLISHED' AND pv.active = true
                """, tenantId);
        List<EligibleTestVariantView> eligibleVariants = loadEligibleVariants(tenantId);
        List<ShippingZoneSnap> activeZones = loadActiveShippingZones(tenantId);
        Instant testVerifiedAt = loadTestCheckoutVerifiedAt(tenantId);
        boolean testOrderExists = hasAuthoritativeTestCheckoutOrder(tenantId);
        LastTestOrderView lastTestOrder = loadLastTestOrder(tenantId);
        TrialSubscriptionView trialSubscription = loadEffectiveSubscriptionSummary(tenantId);

        ReadinessFlags flags = computeReadinessFlags(
                tenant,
                activeTaxRules,
                publishedProducts,
                eligibleVariants,
                activeZones,
                testConn,
                ownerMfaDone,
                testVerifiedAt,
                testOrderExists);
        boolean allReady = isAllRequiredComplete(flags);
        boolean canRun = canRunTestCheckout(flags);
        List<String> blockers = computePublicationBlockers(tenant, flags, primaryHost != null);
        PublicationGateState gate = evaluatePublicationGate(tenantId, tenant, blockers);

        List<OnboardingChecklistItem> items = buildChecklistItems(
                tenant,
                publishedProducts,
                eligibleVariants.size(),
                activeZones.size(),
                testConn,
                liveVerified,
                flags,
                testVerifiedAt,
                gate.status());

        return new MerchantOnboardingReadinessResponse(
                tenantId,
                items,
                canRun,
                allReady,
                flags.testCheckoutCurrent() ? testVerifiedAt : null,
                tenant.storefrontPublished(),
                gate.status(),
                findSamplePin(activeZones),
                eligibleVariants,
                lastTestOrder,
                trialSubscription,
                gate.canPublish(),
                gate.blockers(),
                primaryHost,
                tenant.publishedAt());
    }

    /**
     * Atomically evaluates authoritative readiness, entitlement policy, tenant lifecycle status,
     * owner MFA freshness, and verified primary domain under a {@code FOR UPDATE} tenant lock
     * before transitioning {@code storefront_published} to {@code true}. Safe for duplicate and
     * concurrent retries; performs zero external network calls while holding locks.
     */
    public StorefrontPublicationResponse publishStorefront(
            AuthenticatedActor actor, UUID tenantId, String idempotencyKey, PublishStorefrontRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Storefront publication must execute outside ambient DB transactions.");
        }
        String cleanIdemKey = normalizeIdempotencyKey(idempotencyKey);
        AuthorizedMerchantWorkspace caller =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        if (caller.systemRole() != SystemRole.OWNER) {
            throw CommerceOsException.forbidden("Only the workspace OWNER may publish the storefront.");
        }
        if (actor == null || !actor.mfaEnabled()) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED, "Authenticator MFA is required before publishing.");
        }
        String traceId = MDC.get("traceId");
        Optional<ConnectionReadinessSummary> testConnOpt = testPaymentPort.findTestConnectionSummary(tenantId);

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantRecord locked = tenantDirectory
                    .lockTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant workspace not found."));
            if (locked.status() != TenantStatus.ACTIVE) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Only ACTIVE workspaces may be published (current status: " + locked.status() + ").");
            }
            Optional<TenantDomainRecord> primaryDomain = tenantDirectory.findPrimaryVerifiedDomain(tenantId);
            String primaryHost =
                    primaryDomain.map(TenantDomainRecord::normalizedHost).orElse(null);

            if (locked.storefrontPublished()) {
                Instant existingPublishedAt = loadPublishedAt(tenantId);
                return new StorefrontPublicationResponse(
                        tenantId,
                        true,
                        true,
                        primaryHost,
                        "PUBLISHED",
                        existingPublishedAt,
                        "Storefront is already published.");
            }

            if (!hasVerifiedMerchantEmail(caller.merchantUserId())) {
                throw CommerceOsException.of(
                        ApiErrorCode.EMAIL_VERIFICATION_REQUIRED, "Verify the owner email address before publishing.");
            }

            TenantReadinessRow tenant = loadTenantSettings(tenantId);
            long activeTaxRules = countRows(
                    "SELECT count(*) FROM public.tax_rules WHERE tenant_id = :t AND status = 'ACTIVE'", tenantId);
            long publishedProducts = countRows("""
                    SELECT count(DISTINCT p.id)
                    FROM public.products p
                    JOIN public.product_variants pv ON pv.tenant_id = p.tenant_id AND pv.product_id = p.id
                    WHERE p.tenant_id = :t AND p.status = 'PUBLISHED' AND pv.active = true
                    """, tenantId);
            List<EligibleTestVariantView> eligibleVariants = loadEligibleVariants(tenantId);
            List<ShippingZoneSnap> activeZones = loadActiveShippingZones(tenantId);
            Instant testVerifiedAt = loadTestCheckoutVerifiedAt(tenantId);
            boolean testOrderExists = hasAuthoritativeTestCheckoutOrder(tenantId);

            ReadinessFlags flags = computeReadinessFlags(
                    tenant,
                    activeTaxRules,
                    publishedProducts,
                    eligibleVariants,
                    activeZones,
                    testConnOpt.orElse(null),
                    true,
                    testVerifiedAt,
                    testOrderExists);
            List<String> blockers = computePublicationBlockers(tenant, flags, primaryHost != null);
            if (!blockers.isEmpty()) {
                throw CommerceOsException.conflict(
                        "Storefront publication prerequisites are incomplete: " + String.join(", ", blockers));
            }

            entitlementChecker.requireActiveEntitlementAccess(tenantId);

            Instant now = clock.instant();
            tenantDirectory.markStorefrontPublished(tenantId, now);
            Map<String, Object> auditMeta = new LinkedHashMap<>();
            auditMeta.put("ownerRole", SystemRole.OWNER.name());
            auditMeta.put("primaryHost", primaryHost);
            auditMeta.put("publishedAt", now.toString());
            auditMeta.put("testCheckoutVerifiedAt", testVerifiedAt.toString());
            auditMeta.put("idempotencyKeyHash", sha256Hex(cleanIdemKey));
            recordOnboardingAudit(
                    tenantId,
                    caller.merchantUserId(),
                    "STOREFRONT_PUBLISHED",
                    "tenant:" + tenantId,
                    AuditResult.SUCCESS,
                    auditMeta,
                    now,
                    traceId);
            return new StorefrontPublicationResponse(
                    tenantId, true, false, primaryHost, "PUBLISHED", now, "Storefront published successfully.");
        });
    }

    private TrialSubscriptionView loadEffectiveSubscriptionSummary(UUID tenantId) {
        return jdbcClient
                .sql("""
                        SELECT s.id, p.code, p.name, s.state, s.period_start, s.period_end, s.trial_end, s.grace_end
                        FROM public.subscriptions s
                        JOIN public.plans p ON p.id = s.plan_id
                        WHERE s.tenant_id = :t
                          AND s.state IN ('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED')
                        """)
                .param("t", tenantId)
                .query((rs, rowNum) -> {
                    OffsetDateTime trialEnd = rs.getObject("trial_end", OffsetDateTime.class);
                    OffsetDateTime graceEnd = rs.getObject("grace_end", OffsetDateTime.class);
                    return new TrialSubscriptionView(
                            rs.getObject("id", UUID.class),
                            rs.getString("code"),
                            rs.getString("name"),
                            rs.getString("state"),
                            rs.getObject("period_start", OffsetDateTime.class).toInstant(),
                            rs.getObject("period_end", OffsetDateTime.class).toInstant(),
                            trialEnd == null ? null : trialEnd.toInstant(),
                            graceEnd == null ? null : graceEnd.toInstant(),
                            true,
                            entitlementChecker.resolveEnforcementGateStatus(tenantId));
                })
                .optional()
                .orElse(null);
    }

    private static ReadinessFlags computeReadinessFlags(
            TenantReadinessRow tenant,
            long activeTaxRules,
            long publishedProducts,
            List<EligibleTestVariantView> eligibleVariants,
            List<ShippingZoneSnap> activeZones,
            ConnectionReadinessSummary testConn,
            boolean ownerMfaDone,
            Instant testVerifiedAt,
            boolean testOrderExists) {
        boolean testConnVerified =
                testConn != null && testConn.validationStatus() == PaymentConnectionValidationStatus.VERIFIED;
        boolean testCheckoutCurrent = testVerifiedAt != null
                && testOrderExists
                && testConnVerified
                && !testConn.updatedAt().isAfter(testVerifiedAt);
        return new ReadinessFlags(
                isStoreIdentityComplete(tenant),
                isTaxProfileComplete(tenant, activeTaxRules),
                publishedProducts > 0,
                !eligibleVariants.isEmpty(),
                !activeZones.isEmpty(),
                testConnVerified,
                ownerMfaDone,
                testCheckoutCurrent);
    }

    private List<String> computePublicationBlockers(
            TenantReadinessRow tenant, ReadinessFlags flags, boolean hasPrimaryDomain) {
        List<String> blockers = new ArrayList<>();
        if (tenant.status() != TenantStatus.ACTIVE) {
            blockers.add("TENANT_NOT_ACTIVE");
        }
        if (!hasPrimaryDomain) {
            blockers.add("PRIMARY_DOMAIN_MISSING");
        }
        if (!flags.storeIdentity()) {
            blockers.add("STORE_IDENTITY_INCOMPLETE");
        }
        if (!flags.taxProfile()) {
            blockers.add("TAX_PROFILE_INCOMPLETE");
        }
        if (!flags.catalog()) {
            blockers.add("NO_PUBLISHED_PRODUCT");
        }
        if (!flags.inventory()) {
            blockers.add("NO_AVAILABLE_INVENTORY");
        }
        if (!flags.shipping()) {
            blockers.add("NO_SHIPPING_ZONE");
        }
        if (!flags.testConnVerified()) {
            blockers.add("TEST_PAYMENT_UNVERIFIED");
        }
        if (!flags.ownerMfa()) {
            blockers.add("OWNER_MFA_REQUIRED");
        }
        if (!flags.testCheckoutCurrent()) {
            blockers.add("TEST_CHECKOUT_REQUIRED");
        }
        return List.copyOf(blockers);
    }

    private PublicationGateState evaluatePublicationGate(
            UUID tenantId, TenantReadinessRow tenant, List<String> prerequisiteBlockers) {
        if (tenant.storefrontPublished()) {
            return new PublicationGateState(false, "PUBLISHED", List.of());
        }
        if (tenant.status() != TenantStatus.ACTIVE) {
            return new PublicationGateState(false, "TENANT_INELIGIBLE", prerequisiteBlockers);
        }
        if (!prerequisiteBlockers.isEmpty()) {
            return new PublicationGateState(false, "PREREQUISITES_INCOMPLETE", prerequisiteBlockers);
        }
        try {
            entitlementChecker.requireActiveEntitlementAccess(tenantId);
            return new PublicationGateState(true, PUBLICATION_GATE_READY, List.of());
        } catch (CommerceOsException ex) {
            if (ex.errorCode() == ApiErrorCode.TENANT_RESTRICTED || ex.errorCode() == ApiErrorCode.TENANT_SUSPENDED) {
                return new PublicationGateState(false, "TENANT_INELIGIBLE", List.of("TENANT_INELIGIBLE"));
            }
            return new PublicationGateState(
                    false, PUBLICATION_GATE_SUBSCRIPTION_REQUIRED, List.of(PUBLICATION_GATE_SUBSCRIPTION_REQUIRED));
        }
    }

    private static boolean isAllRequiredComplete(ReadinessFlags flags) {
        return flags.storeIdentity()
                && flags.taxProfile()
                && flags.catalog()
                && flags.inventory()
                && flags.shipping()
                && flags.testConnVerified()
                && flags.ownerMfa()
                && flags.testCheckoutCurrent();
    }

    private static boolean canRunTestCheckout(ReadinessFlags flags) {
        return flags.catalog() && flags.inventory() && flags.shipping() && flags.testConnVerified() && flags.ownerMfa();
    }

    private static List<OnboardingChecklistItem> buildChecklistItems(
            TenantReadinessRow tenant,
            long publishedProducts,
            int eligibleVariantCount,
            int activeZoneCount,
            ConnectionReadinessSummary testConn,
            boolean liveVerified,
            ReadinessFlags flags,
            Instant testVerifiedAt,
            String gateStatus) {
        return List.of(
                storeIdentityItem(flags.storeIdentity()),
                taxProfileItem(tenant.gstType(), flags.taxProfile()),
                catalogItem(publishedProducts, flags.catalog()),
                inventoryItem(eligibleVariantCount, flags.inventory()),
                shippingItem(activeZoneCount, flags.shipping()),
                paymentTestItem(testConn, flags.testConnVerified()),
                ownerMfaItem(flags.ownerMfa()),
                testCheckoutItem(flags.testCheckoutCurrent(), testVerifiedAt),
                livePaymentItem(liveVerified),
                publicationItem(tenant.storefrontPublished(), gateStatus));
    }

    private static OnboardingChecklistItem storeIdentityItem(boolean done) {
        String detail = done
                ? "Legal name, support email, and grievance officer details are configured."
                : "Complete legal name, support email, and grievance contact in Store settings.";
        return new OnboardingChecklistItem(
                "storeIdentity",
                "Business & grievance identity",
                done ? "COMPLETE" : "INCOMPLETE",
                true,
                detail,
                "/settings",
                null);
    }

    private static OnboardingChecklistItem taxProfileItem(String gstType, boolean done) {
        String detail = done
                ? "Tax profile (" + gstType + ") meets baseline configuration."
                : "Complete GSTIN, registered state, and active GST tax rules for REGULAR sellers.";
        return new OnboardingChecklistItem(
                "taxProfile",
                "GST registration & tax rules",
                done ? "COMPLETE" : "INCOMPLETE",
                true,
                detail,
                "/settings",
                "R-05");
    }

    private static OnboardingChecklistItem catalogItem(long count, boolean done) {
        String detail = done
                ? count + " published product(s) with active variants."
                : "Publish at least one product with an active SKU variant.";
        return new OnboardingChecklistItem(
                "catalog",
                "Published product & active variant",
                done ? "COMPLETE" : "NOT_STARTED",
                true,
                detail,
                "/products",
                null);
    }

    private static OnboardingChecklistItem inventoryItem(int count, boolean done) {
        String detail = done
                ? count + " eligible SKU(s) available for checkout testing."
                : "Add positive sellable stock on at least one published variant.";
        return new OnboardingChecklistItem(
                "inventory",
                "Available sellable inventory",
                done ? "COMPLETE" : "INCOMPLETE",
                true,
                detail,
                "/inventory",
                null);
    }

    private static OnboardingChecklistItem shippingItem(int count, boolean done) {
        String detail = done
                ? count + " active shipping zone(s) configured."
                : "Create an active Indian PIN shipping zone with rate rules.";
        return new OnboardingChecklistItem(
                "shippingZone",
                "Shipping zone & rates",
                done ? "COMPLETE" : "NOT_STARTED",
                true,
                detail,
                "/shipping",
                REAL_SHIPROCKET_GATE);
    }

    private static OnboardingChecklistItem paymentTestItem(ConnectionReadinessSummary conn, boolean verified) {
        String status = conn == null ? "NOT_STARTED" : (verified ? "VERIFIED" : "CONFIGURED");
        String detail = conn == null
                ? "Configure a TEST Razorpay connection before running test checkout."
                : (verified
                        ? "TEST connection verified (" + conn.keyIdMasked() + ")."
                        : "TEST connection saved but not verified yet.");
        return new OnboardingChecklistItem(
                "paymentTestConnection",
                "TEST payment gateway verification",
                status,
                true,
                detail,
                "/payments",
                REAL_RAZORPAY_GATE);
    }

    private static OnboardingChecklistItem ownerMfaItem(boolean done) {
        String detail = done
                ? "Multi-factor authentication is enrolled for this owner session."
                : "Enroll authenticator MFA before running privileged operations.";
        return new OnboardingChecklistItem(
                "ownerMfa",
                "Owner authenticator MFA",
                done ? "VERIFIED" : "BLOCKED",
                true,
                detail,
                "/auth/mfa-enroll",
                null);
    }

    private static OnboardingChecklistItem testCheckoutItem(boolean current, Instant verifiedAt) {
        String detail = current
                ? "TEST checkout passed at " + verifiedAt + " with stock hold released."
                : "Run an isolated TEST checkout against your verified TEST payment connection.";
        return new OnboardingChecklistItem(
                "testCheckout",
                "Isolated TEST checkout verification",
                current ? "VERIFIED" : "NOT_STARTED",
                true,
                detail,
                "/onboarding",
                REAL_RAZORPAY_GATE);
    }

    private static OnboardingChecklistItem livePaymentItem(boolean liveVerified) {
        String detail = liveVerified
                ? "LIVE connection verified (never used by the TEST checkout runner)."
                : "Optional during onboarding; required before public LIVE sales.";
        return new OnboardingChecklistItem(
                "paymentLiveConnection",
                "LIVE payment connection (commercial launch)",
                liveVerified ? "VERIFIED" : "NOT_STARTED",
                false,
                detail,
                "/payments",
                REAL_RAZORPAY_GATE);
    }

    private static OnboardingChecklistItem publicationItem(boolean published, String gateStatus) {
        String status;
        String detail;
        String externalGate = null;
        if (published) {
            status = "COMPLETE";
            detail = "Storefront is published and eligible to serve requests on its verified primary domain.";
        } else if ("READY_TO_PUBLISH".equals(gateStatus)) {
            status = "CONFIGURED";
            detail = "All authoritative engineering checks and entitlement verification passed. Ready to publish.";
        } else if (PUBLICATION_GATE_SUBSCRIPTION_REQUIRED.equals(gateStatus)) {
            status = "BLOCKED";
            detail = "Active non-expired workspace subscription entitlement is required before publishing.";
            externalGate = PUBLICATION_GATE_SUBSCRIPTION_REQUIRED;
        } else if ("TENANT_INELIGIBLE".equals(gateStatus)) {
            status = "BLOCKED";
            detail = "Only ACTIVE workspaces may publish their storefront.";
        } else {
            status = "INCOMPLETE";
            detail = "Complete all required onboarding items and isolated TEST checkout before publishing.";
        }
        return new OnboardingChecklistItem(
                "storefrontPublication",
                "Storefront publication gate",
                status,
                true,
                detail,
                "/onboarding",
                externalGate);
    }

    public TestCheckoutResultResponse runIsolatedTestCheckout(
            AuthenticatedActor actor, UUID tenantId, String idempotencyKey, RunTestCheckoutRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Test checkout runner must execute outside ambient DB transactions.");
        }
        String cleanIdemKey = normalizeIdempotencyKey(idempotencyKey);
        AuthorizedMerchantWorkspace caller =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STORE_SETTINGS_MANAGE);
        authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.INTEGRATIONS_MANAGE);
        String traceId = MDC.get("traceId");

        PreparedRun prepared = prepareTestOrderInTx(tenantId, caller.merchantUserId(), cleanIdemKey, request, traceId);
        if (prepared.replayResult() != null) {
            return prepared.replayResult();
        }
        return executePaymentAndFinalize(tenantId, caller.merchantUserId(), prepared, traceId);
    }

    private PreparedRun prepareTestOrderInTx(
            UUID tenantId, UUID actorUserId, String cleanIdemKey, RunTestCheckoutRequest request, String traceId) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Optional<TestCheckoutResultResponse> existing = findExistingTestCheckoutByOpKey(tenantId, cleanIdemKey);
            if (existing.isPresent()) {
                return PreparedRun.replay(existing.get());
            }
            VariantQuoteRow variant = requirePublishedVariant(tenantId, request.variantId());
            UUID locationId = loadActiveStockLocationId(tenantId)
                    .orElseThrow(() -> CommerceOsException.conflict("No active stock location configured."));
            ShippingZoneSnap matchedZone = requireServiceableZone(tenantId, request.postalCode());
            return createDraftAndReserve(
                    tenantId, actorUserId, cleanIdemKey, request, variant, locationId, matchedZone, traceId);
        });
    }

    private PreparedRun createDraftAndReserve(
            UUID tenantId,
            UUID actorUserId,
            String cleanIdemKey,
            RunTestCheckoutRequest request,
            VariantQuoteRow variant,
            UUID locationId,
            ShippingZoneSnap matchedZone,
            String traceId) {
        long shippingPaise = computeZoneShippingPaise(matchedZone, variant.weightGrams() * request.quantity());
        long subtotalPaise = Math.multiplyExact(variant.unitPricePaise(), request.quantity());
        long grandTotalPaise = Math.addExact(subtotalPaise, shippingPaise);
        UUID orderId = UUID.randomUUID();
        String opKey = "onb-test-" + actorUserId + "-" + cleanIdemKey;

        ReservationResult reservation = inventoryReservationPort.reserve(new ReserveStockCommand(
                tenantId,
                opKey,
                null,
                locationId,
                5,
                ActorType.MERCHANT_USER,
                actorUserId.toString(),
                "Isolated onboarding TEST checkout hold",
                List.of(new ReservationLineInput(variant.variantId(), locationId, request.quantity(), null, null)),
                List.of()));

        String contactJson = jsonMapper.writeValueAsString(Map.of(
                "recipientName", "Onboarding Test Runner",
                "email", "test-runner@commerceos.invalid",
                "phone", "9999999999"));
        String addressJson = jsonMapper.writeValueAsString(Map.of(
                "recipientName", "Onboarding Test Runner",
                "line1", "Sandbox Verification Address",
                "city", "Bengaluru",
                "stateCode", resolveStateCode(request.stateCode()),
                "postalCode", request.postalCode(),
                "country", "IN"));
        String policyJson = jsonMapper.writeValueAsString(
                Map.of("testCheckout", true, "idempotencyKey", cleanIdemKey, "source", "merchant_onboarding"));

        String internalGuestHash = orderPlacementPort.hashGuestOrderToken(
                tenantId, orderId, "onboarding-test-" + UUID.randomUUID() + "-" + orderId);
        OrderLineSnapshotInput line =
                buildTestOrderLine(variant, request.quantity(), subtotalPaise, shippingPaise, grandTotalPaise);
        CreatedOrderDraft draft = orderPlacementPort.createPendingPrepaidOrder(new CreateOrderCommand(
                orderId,
                tenantId,
                null,
                null,
                null,
                null,
                true,
                internalGuestHash,
                reservation.expiresAt(),
                contactJson,
                addressJson,
                policyJson,
                subtotalPaise,
                0L,
                shippingPaise,
                0L,
                0L,
                grandTotalPaise,
                0L,
                0L,
                0L,
                0L,
                0L,
                grandTotalPaise,
                List.of(line),
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                traceId));
        orderPlacementPort.finalizeOrderPlacement(new FinalizeOrderCommand(
                tenantId,
                orderId,
                reservation.reservationId(),
                reservation.expiresAt(),
                null,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                traceId));
        return PreparedRun.created(
                orderId,
                draft.order().displayNumber().value(),
                reservation.reservationId(),
                opKey,
                subtotalPaise,
                shippingPaise,
                grandTotalPaise);
    }

    private TestCheckoutResultResponse executePaymentAndFinalize(
            UUID tenantId, UUID actorUserId, PreparedRun prepared, String traceId) {
        TestPaymentOutcome outcome;
        try {
            outcome = testPaymentPort.initiateTestOrderPayment(
                    tenantId, prepared.orderId(), prepared.grandTotalPaise(), "INR", "test_" + prepared.orderNumber());
        } catch (RuntimeException ex) {
            releaseTestReservation(tenantId, prepared.reservationId(), prepared.opKey(), actorUserId);
            throw ex;
        }
        releaseTestReservation(tenantId, prepared.reservationId(), prepared.opKey(), actorUserId);

        Instant now = clock.instant();
        if (!outcome.succeeded()) {
            recordOnboardingAudit(
                    tenantId,
                    actorUserId,
                    "ONBOARDING_TEST_CHECKOUT_FAILED",
                    "order:" + prepared.orderId(),
                    AuditResult.FAILURE,
                    Map.of(
                            "orderNumber",
                            prepared.orderNumber(),
                            "code",
                            outcome.safeFailureCode() == null ? "PROVIDER_FAILED" : outcome.safeFailureCode(),
                            "testOrder",
                            true),
                    now,
                    traceId);
            String reason =
                    outcome.safeFailureReason() == null ? "Provider rejected TEST order." : outcome.safeFailureReason();
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_CONNECTION_UNAVAILABLE, "TEST payment checkout failed: " + reason);
        }
        markTestCheckoutVerified(tenantId, actorUserId, prepared, now, traceId);
        return new TestCheckoutResultResponse(
                "VERIFIED",
                prepared.orderId(),
                prepared.orderNumber(),
                outcome.attemptId(),
                outcome.providerOrderId(),
                prepared.subtotalPaise(),
                prepared.shippingPaise(),
                prepared.grandTotalPaise(),
                "INR",
                "TEST",
                true,
                false,
                now);
    }

    private void markTestCheckoutVerified(
            UUID tenantId, UUID actorUserId, PreparedRun prepared, Instant now, String traceId) {
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.onboarding_states
                            SET test_checkout_verified_at = :now,
                                updated_at = :now
                            WHERE tenant_id = :t
                            """)
                    .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .param("t", tenantId)
                    .update();
            recordOnboardingAudit(
                    tenantId,
                    actorUserId,
                    "ONBOARDING_TEST_CHECKOUT_VERIFIED",
                    "order:" + prepared.orderId(),
                    AuditResult.SUCCESS,
                    Map.of("orderNumber", prepared.orderNumber(), "mode", "TEST", "testOrder", true),
                    now,
                    traceId);
        });
    }

    private VariantQuoteRow requirePublishedVariant(UUID tenantId, UUID variantId) {
        return loadVariantForTest(tenantId, variantId)
                .orElseThrow(() -> CommerceOsException.validationFailed(
                        "Selected product variant is not published or active.",
                        List.of(new FieldViolation(
                                "/variantId",
                                "Choose an active variant belonging to a published product.",
                                "VARIANT_UNAVAILABLE"))));
    }

    private ShippingZoneSnap requireServiceableZone(UUID tenantId, String postalCode) {
        return findZoneForPin(loadActiveShippingZones(tenantId), postalCode)
                .orElseThrow(() -> CommerceOsException.validationFailed(
                        "Postal code is not serviceable by any active shipping zone.",
                        List.of(new FieldViolation(
                                "/postalCode",
                                "No active shipping zone covers PIN " + postalCode + ".",
                                "PIN_UNSERVICEABLE"))));
    }

    private static OrderLineSnapshotInput buildTestOrderLine(
            VariantQuoteRow variant, int qty, long subtotalPaise, long shippingPaise, long grandTotalPaise) {
        return new OrderLineSnapshotInput(
                variant.productId(),
                variant.variantId(),
                "onb-test-" + variant.variantId(),
                variant.productSlug(),
                variant.sku(),
                variant.productTitle(),
                variant.optionSignature() == null ? "" : variant.optionSignature(),
                "{}",
                variant.hsnCode(),
                isNonBlank(variant.taxClass()) ? variant.taxClass() : "STANDARD",
                null,
                null,
                0,
                false,
                qty,
                variant.unitPricePaise(),
                0L,
                variant.unitPricePaise(),
                0L,
                subtotalPaise,
                0L,
                subtotalPaise,
                0L,
                0L,
                0L,
                0L,
                shippingPaise,
                grandTotalPaise,
                List.of());
    }

    private static boolean isStoreIdentityComplete(TenantReadinessRow tenant) {
        return isNonBlank(tenant.legalName())
                && isNonBlank(tenant.supportEmail())
                && isNonBlank(tenant.grievanceName())
                && isNonBlank(tenant.grievanceContact());
    }

    private static boolean isTaxProfileComplete(TenantReadinessRow tenant, long activeTaxRules) {
        if ("UNREGISTERED".equals(tenant.gstType())) {
            return true;
        }
        return isNonBlank(tenant.gstin())
                && isNonBlank(tenant.registeredStateCode())
                && (!"REGULAR".equals(tenant.gstType()) || activeTaxRules > 0);
    }

    private void releaseTestReservation(UUID tenantId, UUID reservationId, String opKey, UUID actorUserId) {
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tenantId,
                () -> inventoryReservationPort.release(new ReleaseReservationCommand(
                        tenantId,
                        reservationId,
                        opKey + "-release",
                        ActorType.MERCHANT_USER,
                        actorUserId.toString(),
                        "Automatic release after isolated onboarding TEST checkout")));
    }

    private Optional<TestCheckoutResultResponse> findExistingTestCheckoutByOpKey(UUID tenantId, String idemKey) {
        return jdbcClient
                .sql("""
                        SELECT o.id, o.display_number, o.subtotal_paise, o.shipping_paise,
                               o.grand_total_paise, pa.id AS attempt_id, pa.provider_order_id, pa.state,
                               os.test_checkout_verified_at
                        FROM public.orders o
                        LEFT JOIN public.payment_attempts pa
                          ON pa.tenant_id = o.tenant_id AND pa.order_id = o.id
                        LEFT JOIN public.onboarding_states os ON os.tenant_id = o.tenant_id
                        WHERE o.tenant_id = :t
                          AND o.is_test = true
                          AND o.policy_snapshot ->> 'idempotencyKey' = :idemKey
                        ORDER BY o.created_at DESC
                        LIMIT 1
                        """)
                .param("t", tenantId)
                .param("idemKey", idemKey)
                .query((rs, rowNum) -> {
                    String state = rs.getString("state");
                    String status = "PENDING".equals(state) || "CAPTURED".equals(state) ? "VERIFIED" : "FAILED";
                    OffsetDateTime verifiedAt = rs.getObject("test_checkout_verified_at", OffsetDateTime.class);
                    return new TestCheckoutResultResponse(
                            status,
                            rs.getObject("id", UUID.class),
                            rs.getString("display_number"),
                            rs.getObject("attempt_id", UUID.class),
                            rs.getString("provider_order_id"),
                            rs.getLong("subtotal_paise"),
                            rs.getLong("shipping_paise"),
                            rs.getLong("grand_total_paise"),
                            "INR",
                            "TEST",
                            true,
                            true,
                            verifiedAt == null ? null : verifiedAt.toInstant());
                })
                .optional();
    }

    private void recordOnboardingAudit(
            UUID tenantId,
            UUID actorUserId,
            String action,
            String resource,
            AuditResult result,
            Map<String, Object> meta,
            Instant now,
            String traceId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                resource,
                result,
                meta,
                now,
                traceId));
    }

    private TenantReadinessRow loadTenantSettings(UUID tenantId) {
        return jdbcClient
                .sql("""
                        SELECT t.status, t.storefront_published, os.published_at,
                               ts.legal_name, ts.support_email, ts.grievance_officer_name,
                               ts.grievance_officer_contact, ts.gst_registration_type,
                               ts.gstin, ts.registered_state_code
                        FROM public.tenants t
                        LEFT JOIN public.tenant_settings ts ON ts.tenant_id = t.id
                        LEFT JOIN public.onboarding_states os ON os.tenant_id = t.id
                        WHERE t.id = :t
                        """)
                .param("t", tenantId)
                .query((rs, rowNum) -> {
                    OffsetDateTime pub = rs.getObject("published_at", OffsetDateTime.class);
                    return new TenantReadinessRow(
                            TenantStatus.valueOf(rs.getString("status")),
                            rs.getBoolean("storefront_published"),
                            pub == null ? null : pub.toInstant(),
                            rs.getString("legal_name"),
                            rs.getString("support_email"),
                            rs.getString("grievance_officer_name"),
                            rs.getString("grievance_officer_contact"),
                            rs.getString("gst_registration_type") == null
                                    ? "UNREGISTERED"
                                    : rs.getString("gst_registration_type"),
                            rs.getString("gstin"),
                            rs.getString("registered_state_code"));
                })
                .single();
    }

    private Instant loadPublishedAt(UUID tenantId) {
        return jdbcClient
                .sql("SELECT published_at FROM public.onboarding_states WHERE tenant_id = :t")
                .param("t", tenantId)
                .query((rs, rowNum) -> {
                    OffsetDateTime ts = rs.getObject(1, OffsetDateTime.class);
                    return ts == null ? null : ts.toInstant();
                })
                .optional()
                .orElse(null);
    }

    private boolean hasAuthoritativeTestCheckoutOrder(UUID tenantId) {
        long count = countRows("""
                SELECT count(*)
                FROM public.orders o
                JOIN public.payment_attempts pa
                  ON pa.tenant_id = o.tenant_id AND pa.order_id = o.id
                WHERE o.tenant_id = :t
                  AND o.is_test = true
                  AND pa.mode = 'TEST'
                  AND pa.state IN ('PENDING', 'AUTHORIZED', 'CAPTURED')
                """, tenantId);
        return count > 0;
    }

    private boolean hasVerifiedMerchantEmail(UUID merchantUserId) {
        Boolean verified = jdbcClient
                .sql("SELECT verified_at IS NOT NULL FROM public.merchant_users WHERE id = :id")
                .param("id", merchantUserId)
                .query(Boolean.class)
                .optional()
                .orElse(false);
        return Boolean.TRUE.equals(verified);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private Instant loadTestCheckoutVerifiedAt(UUID tenantId) {
        return jdbcClient
                .sql("SELECT test_checkout_verified_at FROM public.onboarding_states WHERE tenant_id = :t")
                .param("t", tenantId)
                .query((rs, rowNum) -> {
                    OffsetDateTime ts = rs.getObject(1, OffsetDateTime.class);
                    return ts == null ? null : ts.toInstant();
                })
                .optional()
                .orElse(null);
    }

    private LastTestOrderView loadLastTestOrder(UUID tenantId) {
        return jdbcClient
                .sql("""
                        SELECT o.id, o.display_number, o.status, o.grand_total_paise, o.created_at,
                               pa.provider_order_id
                        FROM public.orders o
                        LEFT JOIN public.payment_attempts pa
                          ON pa.tenant_id = o.tenant_id AND pa.order_id = o.id
                        WHERE o.tenant_id = :t AND o.is_test = true
                        ORDER BY o.created_at DESC, o.id DESC
                        LIMIT 1
                        """)
                .param("t", tenantId)
                .query((rs, rowNum) -> new LastTestOrderView(
                        rs.getObject("id", UUID.class),
                        rs.getString("display_number"),
                        rs.getString("status"),
                        rs.getLong("grand_total_paise"),
                        "INR",
                        rs.getString("provider_order_id"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .optional()
                .orElse(null);
    }

    private List<EligibleTestVariantView> loadEligibleVariants(UUID tenantId) {
        return jdbcClient
                .sql("""
                        SELECT p.id AS product_id, pv.id AS variant_id, p.title, pv.sku,
                               pv.option_signature, pv.price_paise,
                               GREATEST(0, COALESCE(
                                   ii.on_hand - ii.reserved - ii.allocated - ii.quarantine, 0)) AS avail
                        FROM public.products p
                        JOIN public.product_variants pv ON pv.tenant_id = p.tenant_id AND pv.product_id = p.id
                        JOIN public.inventory_items ii ON ii.tenant_id = pv.tenant_id AND ii.variant_id = pv.id
                        WHERE p.tenant_id = :t
                          AND p.status = 'PUBLISHED'
                          AND pv.active = true
                          AND (ii.on_hand - ii.reserved - ii.allocated - ii.quarantine) > 0
                        ORDER BY p.title ASC, pv.sku ASC
                        LIMIT 10
                        """)
                .param("t", tenantId)
                .query((rs, rowNum) -> new EligibleTestVariantView(
                        rs.getObject("product_id", UUID.class),
                        rs.getObject("variant_id", UUID.class),
                        rs.getString("title"),
                        rs.getString("sku"),
                        rs.getString("option_signature"),
                        rs.getLong("price_paise"),
                        rs.getLong("avail")))
                .list();
    }

    private Optional<VariantQuoteRow> loadVariantForTest(UUID tenantId, UUID variantId) {
        return jdbcClient
                .sql("""
                        SELECT p.id AS product_id, p.slug, p.title, p.tax_class, p.hsn_code,
                               pv.id AS variant_id, pv.sku, pv.option_signature, pv.price_paise, pv.weight_g
                        FROM public.products p
                        JOIN public.product_variants pv ON pv.tenant_id = p.tenant_id AND pv.product_id = p.id
                        WHERE p.tenant_id = :t AND pv.id = :v AND p.status = 'PUBLISHED' AND pv.active = true
                        """)
                .param("t", tenantId)
                .param("v", variantId)
                .query((rs, rowNum) -> new VariantQuoteRow(
                        rs.getObject("product_id", UUID.class),
                        rs.getString("slug"),
                        rs.getString("title"),
                        rs.getString("tax_class"),
                        rs.getString("hsn_code"),
                        rs.getObject("variant_id", UUID.class),
                        rs.getString("sku"),
                        rs.getString("option_signature"),
                        rs.getLong("price_paise"),
                        rs.getInt("weight_g")))
                .optional();
    }

    private Optional<UUID> loadActiveStockLocationId(UUID tenantId) {
        return jdbcClient
                .sql("SELECT id FROM public.stock_locations WHERE tenant_id = :t AND active = true LIMIT 1")
                .param("t", tenantId)
                .query(UUID.class)
                .optional();
    }

    private List<ShippingZoneSnap> loadActiveShippingZones(UUID tenantId) {
        return jdbcClient
                .sql("""
                        SELECT method, postal_rules::text AS postal_json, rate_rules::text AS rate_json
                        FROM public.shipping_zones
                        WHERE tenant_id = :t AND active = true
                        ORDER BY created_at ASC
                        """)
                .param("t", tenantId)
                .query((rs, rowNum) -> new ShippingZoneSnap(
                        rs.getString("method"), rs.getString("postal_json"), rs.getString("rate_json")))
                .list();
    }

    private Optional<ShippingZoneSnap> findZoneForPin(List<ShippingZoneSnap> zones, String pin) {
        for (ShippingZoneSnap z : zones) {
            try {
                JsonNode node = jsonMapper.readTree(z.postalJson()).path("pins");
                if (node.isArray()) {
                    for (JsonNode p : node) {
                        if (pin.equals(p.asString())) {
                            return Optional.of(z);
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Skip malformed legacy row.
            }
        }
        return Optional.empty();
    }

    private String findSamplePin(List<ShippingZoneSnap> zones) {
        for (ShippingZoneSnap z : zones) {
            try {
                JsonNode node = jsonMapper.readTree(z.postalJson()).path("pins");
                if (node.isArray() && !node.isEmpty()) {
                    return node.get(0).asString();
                }
            } catch (RuntimeException ignored) {
                // Skip malformed row.
            }
        }
        return null;
    }

    private long computeZoneShippingPaise(ShippingZoneSnap zone, int totalWeightGrams) {
        try {
            JsonNode rates = jsonMapper.readTree(zone.rateJson());
            if ("FLAT".equals(zone.method())) {
                return Math.max(0L, rates.path("flatChargePaise").asLong(0L));
            }
            JsonNode slabs = rates.path("slabs");
            if (slabs.isArray() && !slabs.isEmpty()) {
                for (JsonNode s : slabs) {
                    int minEx = s.path("minimumExclusiveGrams").asInt(0);
                    int maxIn = s.path("maximumInclusiveGrams").asInt(Integer.MAX_VALUE);
                    if (totalWeightGrams > minEx && totalWeightGrams <= maxIn) {
                        return Math.max(0L, s.path("chargePaise").asLong(0L));
                    }
                }
                return Math.max(
                        0L, slabs.get(slabs.size() - 1).path("chargePaise").asLong(0L));
            }
        } catch (RuntimeException ignored) {
            // Fall through to 0.
        }
        return 0L;
    }

    private long countRows(String sql, UUID tenantId) {
        Long val = jdbcClient.sql(sql).param("t", tenantId).query(Long.class).single();
        return val == null ? 0L : val;
    }

    private static String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header is required.",
                    List.of(new FieldViolation("/idempotencyKey", "Provide an Idempotency-Key header.", "REQUIRED")));
        }
        String clean = SafeMetadataSanitizer.sanitizeSummary(raw.trim(), 128);
        if (clean.length() < 8) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key must be at least 8 characters.",
                    List.of(new FieldViolation("/idempotencyKey", "Minimum length is 8 characters.", "MIN_LENGTH")));
        }
        return clean;
    }

    private static String resolveStateCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "KA";
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        return norm.matches("^[A-Z0-9]{2,8}$") ? norm : "KA";
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private record ReadinessFlags(
            boolean storeIdentity,
            boolean taxProfile,
            boolean catalog,
            boolean inventory,
            boolean shipping,
            boolean testConnVerified,
            boolean ownerMfa,
            boolean testCheckoutCurrent) {}

    private record PublicationGateState(boolean canPublish, String status, List<String> blockers) {}

    private record TenantReadinessRow(
            TenantStatus status,
            boolean storefrontPublished,
            Instant publishedAt,
            String legalName,
            String supportEmail,
            String grievanceName,
            String grievanceContact,
            String gstType,
            String gstin,
            String registeredStateCode) {}

    private record ShippingZoneSnap(String method, String postalJson, String rateJson) {}

    private record VariantQuoteRow(
            UUID productId,
            String productSlug,
            String productTitle,
            String taxClass,
            String hsnCode,
            UUID variantId,
            String sku,
            String optionSignature,
            long unitPricePaise,
            int weightGrams) {}

    private record PreparedRun(
            TestCheckoutResultResponse replayResult,
            UUID orderId,
            String orderNumber,
            UUID reservationId,
            String opKey,
            long subtotalPaise,
            long shippingPaise,
            long grandTotalPaise) {

        static PreparedRun replay(TestCheckoutResultResponse result) {
            return new PreparedRun(result, null, null, null, null, 0, 0, 0);
        }

        static PreparedRun created(
                UUID orderId,
                String orderNumber,
                UUID reservationId,
                String opKey,
                long subtotalPaise,
                long shippingPaise,
                long grandTotalPaise) {
            return new PreparedRun(
                    null, orderId, orderNumber, reservationId, opKey, subtotalPaise, shippingPaise, grandTotalPaise);
        }
    }
}
