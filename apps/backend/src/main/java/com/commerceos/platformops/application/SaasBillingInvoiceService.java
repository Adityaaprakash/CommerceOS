package com.commerceos.platformops.application;

import com.commerceos.platformops.application.MerchantSubscriptionDtos.BillingInvoiceDownloadResponse;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.BillingInvoiceView;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.internal.billing.BillingInvoiceJdbcRepository;
import com.commerceos.platformops.internal.billing.BillingInvoiceJdbcRepository.BillingInvoiceRecord;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.platformops.internal.billing.SaasBillingInvoicePdfRenderer;
import com.commerceos.platformops.internal.billing.SaasBillingTaxCalculator;
import com.commerceos.platformops.internal.billing.SaasBillingTaxCalculator.TaxBreakdown;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.SubscriptionDetailRecord;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.PresignedUrl;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import com.commerceos.tenancy.application.TenantModels.TenantTaxSettings;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Authoritative B2B SaaS subscription invoice issuance, private S3 PDF storage, and OWNER-only
 * retrieval/download service. Strictly isolated from merchant commerce customer invoices.
 * Keeps {@code R-05} CA/GST provisional status explicit and never fabricates GSTINs/SAC codes.
 */
@Service
public class SaasBillingInvoiceService {

    private final BillingInvoiceJdbcRepository invoiceRepository;
    private final SaasBillingInvoicePdfRenderer pdfRenderer;
    private final StoragePort storagePort;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MerchantAuthorizationGuard authorizationGuard;
    private final OutboxPublisher outboxPublisher;
    private final PlatformBillingProperties properties;
    private final ObjectMapper objectMapper;

    public SaasBillingInvoiceService(
            BillingInvoiceJdbcRepository invoiceRepository,
            SaasBillingInvoicePdfRenderer pdfRenderer,
            StoragePort storagePort,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            MerchantAuthorizationGuard authorizationGuard,
            OutboxPublisher outboxPublisher,
            PlatformBillingProperties properties,
            ObjectMapper objectMapper) {
        this.invoiceRepository = Objects.requireNonNull(invoiceRepository, "invoiceRepository must not be null");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    /**
     * Issues one immutable B2B SaaS invoice idempotently for a confirmed paid activation/renewal
     * inside the caller's locked tenant transaction. Duplicate replays or renewals return existing.
     */
    public BillingInvoiceRecord issueConfirmedInvoiceInTx(
            SubscriptionDetailRecord sub,
            PlanDefinition plan,
            Instant periodStart,
            Instant periodEnd,
            String providerPaymentId,
            String externalInvoiceId,
            Instant paidAt) {
        Objects.requireNonNull(sub, "sub must not be null");
        Objects.requireNonNull(plan, "plan must not be null");
        String resolvedExtId = (externalInvoiceId == null || externalInvoiceId.isBlank())
                ? "cycle:" + sub.id() + ":" + periodStart.getEpochSecond() + ":" + periodEnd.getEpochSecond()
                : externalInvoiceId.trim();
        Optional<BillingInvoiceRecord> existing = invoiceRepository.findExistingByExternalIdOrCycle(
                sub.tenantId(), sub.id(), resolvedExtId, periodStart, periodEnd);
        if (existing.isPresent()) {
            return existing.get();
        }
        var invCfg = properties.invoice();
        Optional<PublicTenantProfile> profileOpt = tenantDirectory.findPublicTenantProfile(sub.tenantId());
        Optional<TenantTaxSettings> taxOpt = tenantDirectory.findTaxSettings(sub.tenantId());
        String merchantLegalName =
                profileOpt.map(PublicTenantProfile::displayName).orElse("Merchant Workspace");
        String merchantGstin = taxOpt.map(TenantTaxSettings::gstin).orElse(null);
        String placeOfSupply =
                taxOpt.map(TenantTaxSettings::registeredStateCode).orElse(null);
        TaxBreakdown tax = SaasBillingTaxCalculator.compute(
                plan.monthlyPricePaise(),
                invCfg.defaultTaxRateBps(),
                invCfg.sellerGstin(),
                invCfg.sellerStateCode(),
                placeOfSupply,
                invCfg.provisional());
        String fiscalSeries = SaasBillingTaxCalculator.fiscalSeries(paidAt);
        long seq = invoiceRepository.allocateNextSequenceInTx(fiscalSeries, paidAt);
        String invoiceNumber = SaasBillingTaxCalculator.formatInvoiceNumber(invCfg.prefix(), fiscalSeries, seq);
        UUID invoiceId = UUID.randomUUID();
        String snapshot = buildSnapshotJson(
                invoiceId,
                invoiceNumber,
                plan,
                tax,
                merchantLegalName,
                merchantGstin,
                placeOfSupply,
                providerPaymentId,
                resolvedExtId,
                periodStart,
                periodEnd,
                paidAt);

        BillingInvoiceRecord candidate = new BillingInvoiceRecord(
                invoiceId,
                sub.tenantId(),
                sub.id(),
                invoiceNumber,
                fiscalSeries,
                resolvedExtId,
                sub.provider() == null ? properties.provider() : sub.provider(),
                providerPaymentId,
                plan.code(),
                plan.version(),
                plan.billingInterval(),
                periodStart,
                periodEnd,
                plan.currency(),
                tax.baseAmountPaise(),
                tax.taxRateBps(),
                tax.cgstPaise(),
                tax.sgstPaise(),
                tax.igstPaise(),
                tax.taxPaise(),
                tax.totalAmountPaise(),
                tax.supplyType(),
                blankToNull(invCfg.sellerLegalName()),
                blankToNull(invCfg.sellerGstin()),
                blankToNull(invCfg.sellerStateCode()),
                merchantLegalName,
                blankToNull(merchantGstin),
                blankToNull(placeOfSupply),
                blankToNull(invCfg.sacCode()),
                tax.provisional(),
                "PAID",
                snapshot,
                null,
                paidAt,
                paidAt,
                paidAt);

        Optional<BillingInvoiceRecord> inserted = invoiceRepository.insertIdempotentlyInTx(candidate);
        if (inserted.isEmpty()) {
            return invoiceRepository
                    .findExistingByExternalIdOrCycle(sub.tenantId(), sub.id(), resolvedExtId, periodStart, periodEnd)
                    .orElseThrow(() -> new IllegalStateException("Concurrent billing invoice insert conflict"));
        }
        BillingInvoiceRecord saved = inserted.get();
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                saved.tenantId(),
                null,
                "BillingInvoice",
                saved.id().toString(),
                1L,
                "billing.invoice_issued",
                1,
                Map.of(
                        "invoiceId", saved.id().toString(),
                        "invoiceNumber", saved.invoiceNumber(),
                        "totalAmountPaise", saved.totalAmountPaise(),
                        "currency", saved.currency(),
                        "gstProvisional", saved.gstProvisional()),
                null,
                null));
        return saved;
    }

    public List<BillingInvoiceView> listInvoices(AuthenticatedActor actor, UUID tenantId, int limit) {
        requireOwner(actor, tenantId);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> invoiceRepository.listByTenant(tenantId, limit).stream()
                        .map(SaasBillingInvoiceService::toView)
                        .toList());
    }

    public BillingInvoiceDownloadResponse getInvoiceDownload(AuthenticatedActor actor, UUID tenantId, UUID invoiceId) {
        requireOwner(actor, tenantId);
        BillingInvoiceRecord invoice = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> invoiceRepository
                        .findById(tenantId, invoiceId)
                        .orElseThrow(() -> CommerceOsException.notFound("SaaS billing invoice was not found.")));
        String objectKey = ensurePdfUploadedOutsideTx(invoice);
        try {
            PresignedUrl presigned = storagePort.createPresignedDownload(
                    new StoredObjectRef(StorageBucketPurpose.INVOICES, objectKey),
                    properties.invoice().downloadUrlTtl(),
                    "application/pdf",
                    "attachment; filename=\"" + sanitizeFileName(invoice.invoiceNumber()) + ".pdf\"");
            return new BillingInvoiceDownloadResponse(
                    invoice.id(),
                    invoice.invoiceNumber(),
                    "application/pdf",
                    presigned.url(),
                    presigned.expiresAt(),
                    invoice.gstProvisional());
        } catch (RuntimeException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.MEDIA_STORAGE_UNAVAILABLE, "Private invoice storage is currently unavailable.");
        }
    }

    private String ensurePdfUploadedOutsideTx(BillingInvoiceRecord invoice) {
        if (invoice.objectKey() != null && !invoice.objectKey().isBlank()) {
            return invoice.objectKey();
        }
        String key = "saas-billing/" + invoice.tenantId() + "/" + invoice.id() + ".pdf";
        byte[] pdfBytes = pdfRenderer.render(invoice);
        try {
            storagePort.putTrustedBytes(
                    new StoredObjectRef(StorageBucketPurpose.INVOICES, key), "application/pdf", pdfBytes);
        } catch (RuntimeException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.MEDIA_STORAGE_UNAVAILABLE, "Unable to store SaaS billing invoice PDF.");
        }
        tenantTxExecutor.executeInTenantTransaction(
                invoice.tenantId(),
                () -> invoiceRepository.attachObjectKeyOnceInTx(invoice.tenantId(), invoice.id(), key));
        return key;
    }

    private void requireOwner(AuthenticatedActor actor, UUID tenantId) {
        var caller = authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.BILLING_MANAGE);
        if (caller.systemRole() != SystemRole.OWNER) {
            throw CommerceOsException.forbidden("Only the workspace OWNER may access SaaS billing invoices.");
        }
    }

    private String buildSnapshotJson(
            UUID invoiceId,
            String invoiceNumber,
            PlanDefinition plan,
            TaxBreakdown tax,
            String merchantLegalName,
            String merchantGstin,
            String placeOfSupply,
            String providerPaymentId,
            String externalInvoiceId,
            Instant periodStart,
            Instant periodEnd,
            Instant paidAt) {
        var invCfg = properties.invoice();
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("invoiceId", invoiceId.toString());
        snap.put("invoiceNumber", invoiceNumber);
        snap.put("planCode", plan.code());
        snap.put("planVersion", plan.version());
        snap.put("billingInterval", plan.billingInterval().name());
        snap.put("baseAmountPaise", tax.baseAmountPaise());
        snap.put("taxRateBps", tax.taxRateBps());
        snap.put("cgstPaise", tax.cgstPaise());
        snap.put("sgstPaise", tax.sgstPaise());
        snap.put("igstPaise", tax.igstPaise());
        snap.put("taxPaise", tax.taxPaise());
        snap.put("totalAmountPaise", tax.totalAmountPaise());
        snap.put("supplyType", tax.supplyType());
        snap.put("gstProvisional", tax.provisional());
        snap.put("sellerLegalName", blankToNull(invCfg.sellerLegalName()));
        snap.put("sellerGstin", blankToNull(invCfg.sellerGstin()));
        snap.put("sellerStateCode", blankToNull(invCfg.sellerStateCode()));
        snap.put("sacCode", blankToNull(invCfg.sacCode()));
        snap.put("merchantLegalName", merchantLegalName);
        snap.put("merchantGstin", blankToNull(merchantGstin));
        snap.put("placeOfSupply", blankToNull(placeOfSupply));
        snap.put("providerPaymentId", providerPaymentId);
        snap.put("externalInvoiceId", externalInvoiceId);
        snap.put("periodStart", periodStart.toString());
        snap.put("periodEnd", periodEnd.toString());
        snap.put("paidAt", paidAt.toString());
        return objectMapper.writeValueAsString(snap);
    }

    public static BillingInvoiceView toView(BillingInvoiceRecord row) {
        return new BillingInvoiceView(
                row.id(),
                row.invoiceNumber(),
                row.fiscalSeries(),
                row.planCode(),
                row.planVersion(),
                row.billingInterval().name(),
                row.periodStart(),
                row.periodEnd(),
                row.currency(),
                row.baseAmountPaise(),
                row.taxRateBps(),
                row.cgstPaise(),
                row.sgstPaise(),
                row.igstPaise(),
                row.taxPaise(),
                row.totalAmountPaise(),
                row.supplyType(),
                row.merchantGstin(),
                row.placeOfSupply(),
                row.sacCode(),
                row.gstProvisional(),
                row.state(),
                row.issuedAt(),
                row.paidAt(),
                row.objectKey() != null && !row.objectKey().isBlank());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String sanitizeFileName(String invoiceNumber) {
        return invoiceNumber.replaceAll("[^A-Za-z0-9_-]", "_");
    }
}
