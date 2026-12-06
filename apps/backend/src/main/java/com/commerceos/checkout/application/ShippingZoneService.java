package com.commerceos.checkout.application;

import com.commerceos.checkout.application.ShippingZoneDtos.CreateShippingZoneRequest;
import com.commerceos.checkout.application.ShippingZoneDtos.ShippingZonePageResponse;
import com.commerceos.checkout.application.ShippingZoneDtos.ShippingZoneResponse;
import com.commerceos.checkout.application.ShippingZoneDtos.UpdateShippingZoneRequest;
import com.commerceos.checkout.domain.ShippingPostalPolicy;
import com.commerceos.checkout.domain.ShippingRatePolicy;
import com.commerceos.checkout.domain.ShippingZone;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.ShippingZoneJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Merchant-controlled, versioned shipping-zone configuration. */
@Service
public class ShippingZoneService {
    private final MerchantAuthorizationGuard auth;
    private final ShippingZoneJdbcRepository repository;
    private final TenantTransactionExecutor tx;
    private final AuditRecorder audit;
    private final Clock clock;
    private final CheckoutCursorCodec cursorCodec;

    public ShippingZoneService(
            MerchantAuthorizationGuard auth,
            ShippingZoneJdbcRepository repository,
            TenantTransactionExecutor tx,
            AuditRecorder audit,
            Clock clock,
            CheckoutCursorCodec cursorCodec) {
        this.auth = Objects.requireNonNull(auth);
        this.repository = Objects.requireNonNull(repository);
        this.tx = Objects.requireNonNull(tx);
        this.audit = Objects.requireNonNull(audit);
        this.clock = Objects.requireNonNull(clock);
        this.cursorCodec = Objects.requireNonNull(cursorCodec);
    }

    public ShippingZoneResponse create(AuthenticatedActor actor, UUID tenantId, CreateShippingZoneRequest request) {
        var workspace = auth.requirePermission(actor, tenantId, WorkspacePermission.INVENTORY_MANAGE);
        Instant now = clock.instant();
        ShippingZone zone = build(
                UUID.randomUUID(),
                tenantId,
                request.name(),
                request.postalRules(),
                request.method(),
                request.rateRules(),
                request.codRules(),
                request.active(),
                1,
                now,
                now);
        return tx.executeInTenantTransaction(tenantId, () -> {
            auth.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INVENTORY_MANAGE);
            repository.lockZoneConfiguration(tenantId);
            assertNoOverlap(zone);
            try {
                repository.insert(zone);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("Shipping zone name already exists.");
            }
            record(workspace.merchantUserId(), "SHIPPING_ZONE_CREATED", zone, now);
            return response(zone);
        });
    }

    public ShippingZoneResponse get(AuthenticatedActor actor, UUID tenantId, UUID id) {
        auth.requirePermission(actor, tenantId, WorkspacePermission.INVENTORY_MANAGE);
        return tx.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> response(repository
                        .findById(tenantId, id)
                        .orElseThrow(() -> CommerceOsException.notFound("Shipping zone was not found."))));
    }

    public ShippingZonePageResponse list(AuthenticatedActor actor, UUID tenantId, String cursor, Integer limit) {
        auth.requirePermission(actor, tenantId, WorkspacePermission.INVENTORY_MANAGE);
        int size = limit == null ? 20 : limit;
        if (size < 1 || size > 100) {
            throw CommerceOsException.validationFailed("Page size must be between 1 and 100.", List.of());
        }
        DecodedCursor decoded = cursorCodec.decodeAndVerify(cursor, tenantId, "merchant_shipping_zones", "");
        List<ShippingZone> rows = tx.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> repository.list(
                        tenantId,
                        decoded == null ? null : decoded.timestamp(),
                        decoded == null ? null : decoded.id(),
                        size + 1));
        boolean more = rows.size() > size;
        List<ShippingZone> page = more ? rows.subList(0, size) : rows;
        String next = more
                ? cursorCodec.encode(
                        tenantId,
                        "merchant_shipping_zones",
                        "",
                        page.getLast().createdAt(),
                        page.getLast().id())
                : null;
        return new ShippingZonePageResponse(
                page.stream().map(ShippingZoneService::response).toList(), next, more);
    }

    public ShippingZoneResponse update(
            AuthenticatedActor actor, UUID tenantId, UUID id, long version, UpdateShippingZoneRequest request) {
        var workspace = auth.requirePermission(actor, tenantId, WorkspacePermission.INVENTORY_MANAGE);
        Instant now = clock.instant();
        return tx.executeInTenantTransaction(tenantId, () -> {
            auth.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.INVENTORY_MANAGE);
            repository.lockZoneConfiguration(tenantId);
            ShippingZone old = repository
                    .lockById(tenantId, id)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipping zone was not found."));
            if (old.version() != version) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Shipping zone ETag mismatch; reload and retry.");
            }
            ShippingZone updated = build(
                    id,
                    tenantId,
                    request.name() == null ? old.name() : request.name(),
                    request.postalRules() == null ? old.postalRules() : request.postalRules(),
                    request.method() == null ? old.method() : request.method(),
                    request.rateRules() == null ? old.rateRules() : request.rateRules(),
                    request.codRules() == null ? old.codRules() : request.codRules(),
                    request.active() == null ? old.active() : request.active(),
                    old.version() + 1,
                    old.createdAt(),
                    now);
            assertNoOverlap(updated);
            if (repository.update(updated, version) != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent shipping zone update detected.");
            }
            record(workspace.merchantUserId(), "SHIPPING_ZONE_UPDATED", updated, now);
            return response(updated);
        });
    }

    private void assertNoOverlap(ShippingZone zone) {
        if (zone.active()
                && repository.hasActivePinOverlap(
                        zone.tenantId(),
                        zone.id(),
                        zone.postalRules().get("pins").toString())) {
            throw CommerceOsException.conflict("Active shipping zones cannot share a postal code.");
        }
    }

    private ShippingZone build(
            UUID id,
            UUID tenantId,
            String name,
            JsonNode postal,
            ShippingRatePolicy.Method method,
            JsonNode rates,
            JsonNode cod,
            Boolean active,
            long version,
            Instant created,
            Instant updated) {
        if (name == null || name.isBlank() || name.trim().length() > 120) {
            throw CommerceOsException.validationFailed("Invalid shipping zone.", List.of());
        }
        if (postal == null || !postal.isObject() || rates == null || !rates.isObject()) {
            throw CommerceOsException.validationFailed("Shipping rules must be JSON objects.", List.of());
        }
        JsonNode codValue = cod == null ? JsonMapper.builder().build().createObjectNode() : cod;
        if (!codValue.isObject()) {
            throw CommerceOsException.validationFailed("COD rules must be a JSON object.", List.of());
        }
        validateRules(postal, method, rates, codValue);
        return new ShippingZone(
                id,
                tenantId,
                name.trim(),
                postal,
                method,
                rates,
                codValue,
                active == null || active,
                version,
                created,
                updated);
    }

    private static void validateRules(JsonNode postal, ShippingRatePolicy.Method method, JsonNode rates, JsonNode cod) {
        try {
            validatePostal(postal);
            validateRates(method, rates);
            validateCod(cod);
        } catch (RuntimeException ex) {
            throw CommerceOsException.validationFailed("Invalid shipping zone configuration.", List.of());
        }
    }

    private static void validatePostal(JsonNode postal) {
        requireKeys(postal, Set.of("pins"));
        JsonNode pins = postal.get("pins");
        if (pins == null || !pins.isArray() || pins.size() == 0 || pins.size() > 1000) {
            throw new IllegalArgumentException();
        }
        Set<String> values = new HashSet<>();
        for (JsonNode pin : pins) {
            if (!pin.isString() || !values.add(pin.asString())) {
                throw new IllegalArgumentException();
            }
        }
        ShippingPostalPolicy.validate(values);
    }

    static void validateRates(ShippingRatePolicy.Method method, JsonNode rates) {
        if (method == null) {
            throw new IllegalArgumentException();
        }
        requireKeys(
                rates,
                method == ShippingRatePolicy.Method.FLAT
                        ? Set.of("flatChargePaise", "freeShippingThresholdPaise", "shippingTaxRuleId")
                        : Set.of("slabs", "freeShippingThresholdPaise", "shippingTaxRuleId"));
        validateRuleId(rates, "shippingTaxRuleId");
        if (rates.has("freeShippingThresholdPaise")) {
            amount(rates.get("freeShippingThresholdPaise"));
        }
        if (method == ShippingRatePolicy.Method.FLAT) {
            amount(rates.get("flatChargePaise"));
            return;
        }
        JsonNode slabs = rates.get("slabs");
        if (slabs == null || !slabs.isArray() || slabs.size() > 100) {
            throw new IllegalArgumentException();
        }
        List<ShippingRatePolicy.WeightSlab> parsed = new ArrayList<>();
        for (JsonNode slab : slabs) {
            requireKeys(slab, Set.of("minimumExclusiveGrams", "maximumInclusiveGrams", "chargePaise"));
            parsed.add(new ShippingRatePolicy.WeightSlab(
                    Math.toIntExact(amount(slab.get("minimumExclusiveGrams"))),
                    Math.toIntExact(amount(slab.get("maximumInclusiveGrams"))),
                    amount(slab.get("chargePaise"))));
        }
        ShippingRatePolicy.validateSlabs(parsed);
    }

    static void validateCod(JsonNode cod) {
        requireKeys(
                cod, Set.of("enabled", "feePaise", "minimumPaise", "maximumPaise", "allowCustomItems", "taxRuleId"));
        validateRuleId(cod, "taxRuleId");
        for (String key : List.of("enabled", "allowCustomItems")) {
            if (cod.has(key) && !cod.get(key).isBoolean()) {
                throw new IllegalArgumentException();
            }
        }
        for (String key : List.of("feePaise", "minimumPaise", "maximumPaise")) {
            if (cod.has(key)) {
                amount(cod.get(key));
            }
        }
        if (cod.has("minimumPaise")
                && cod.has("maximumPaise")
                && amount(cod.get("minimumPaise")) > amount(cod.get("maximumPaise"))) {
            throw new IllegalArgumentException();
        }
    }

    private static void validateRuleId(JsonNode node, String field) {
        if (node.has(field)) {
            if (!node.get(field).isString()) {
                throw new IllegalArgumentException();
            }
            UUID.fromString(node.get(field).asString());
        }
    }

    private static void requireKeys(JsonNode node, Set<String> keys) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException();
        }
        node.propertyNames().forEach(key -> {
            if (!keys.contains(key)) {
                throw new IllegalArgumentException();
            }
        });
    }

    private static long amount(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new IllegalArgumentException();
        }
        long value = node.asLong();
        if (value < 0 || value > 9_007_199_254_740_991L) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    private void record(UUID actor, String action, ShippingZone z, Instant now) {
        audit.recordTenant(new TenantAuditEntry(
                z.tenantId(),
                actor.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "shipping_zone:" + z.id(),
                AuditResult.SUCCESS,
                Map.of("name", z.name(), "method", z.method().name(), "active", z.active(), "version", z.version()),
                now,
                MDC.get("traceId")));
    }

    private static ShippingZoneResponse response(ShippingZone z) {
        return new ShippingZoneResponse(
                z.id(),
                z.name(),
                z.postalRules(),
                z.method(),
                z.rateRules(),
                z.codRules(),
                z.active(),
                z.version(),
                z.createdAt(),
                z.updatedAt());
    }
}
