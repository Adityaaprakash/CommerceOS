package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogVariantDtos.AttributePageResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.AttributeResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.AttributeValueResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.CreateAttributeRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.CreateAttributeValueRequest;
import com.commerceos.catalog.domain.AttributeDefinition;
import com.commerceos.catalog.domain.AttributeValue;
import com.commerceos.catalog.domain.CatalogInputPolicy;
import com.commerceos.catalog.domain.VariantInputPolicy;
import com.commerceos.catalog.internal.persistence.AttributeJdbcRepository;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedCursor;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application service managing minimal tenant-scoped attributes and option values needed for
 * variant-axis integrity (Phase 3B) without exposing Phase 3C catalog filtering/discovery.
 */
@Service
public class AttributeService {

    private static final String CURSOR_SCOPE = "ATTRIBUTES";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final AttributeJdbcRepository attributeRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CatalogCursorCodec cursorCodec;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public AttributeService(
            MerchantAuthorizationGuard authorizationGuard,
            AttributeJdbcRepository attributeRepository,
            TenantTransactionExecutor tenantTxExecutor,
            CatalogCursorCodec cursorCodec,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.attributeRepository = Objects.requireNonNull(attributeRepository, "attributeRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public AttributePageResponse listAttributes(
            AuthenticatedActor actor, UUID tenantId, Boolean variantAxis, String cursor, Integer limit) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        int pageSize = normalizeLimit(limit);
        String filterFingerprint = "variantAxis=" + variantAxis;
        DecodedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<AttributeDefinition> rows = attributeRepository.listKeyset(
                    tenantId,
                    variantAxis,
                    decoded == null ? null : decoded.createdAt(),
                    decoded == null ? null : decoded.id(),
                    pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<AttributeDefinition> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            List<UUID> attrIds = pageItems.stream().map(AttributeDefinition::id).toList();
            Map<UUID, List<AttributeValue>> valuesByAttr = new LinkedHashMap<>();
            for (AttributeValue val : attributeRepository.findValuesByAttributeIds(tenantId, attrIds)) {
                valuesByAttr
                        .computeIfAbsent(val.attributeId(), k -> new ArrayList<>())
                        .add(val);
            }
            List<AttributeResponse> responses = pageItems.stream()
                    .map(attr -> toResponse(attr, valuesByAttr.getOrDefault(attr.id(), List.of())))
                    .toList();
            String nextCursor = hasMore
                    ? cursorCodec.encode(
                            tenantId,
                            CURSOR_SCOPE,
                            filterFingerprint,
                            pageItems.getLast().createdAt(),
                            pageItems.getLast().id())
                    : null;
            return new AttributePageResponse(responses, nextCursor, hasMore);
        });
    }

    public AttributeResponse getAttribute(AuthenticatedActor actor, UUID tenantId, UUID attributeId) {
        Objects.requireNonNull(attributeId, "attributeId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            AttributeDefinition def = attributeRepository
                    .findAttributeById(tenantId, attributeId)
                    .orElseThrow(() -> CommerceOsException.notFound("Attribute was not found."));
            List<AttributeValue> values = attributeRepository.findValuesByAttributeId(tenantId, attributeId);
            return toResponse(def, values);
        });
    }

    public AttributeResponse createAttribute(AuthenticatedActor actor, UUID tenantId, CreateAttributeRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        Instant now = clock.instant();
        List<FieldViolation> violations = new ArrayList<>();
        String code =
                VariantInputPolicy.normalizeAttributeOrValueCode(request.code(), "/code", "Attribute", violations);
        String label = CatalogInputPolicy.normalizeSingleLineText(
                request.label(),
                "/label",
                "Attribute label",
                VariantInputPolicy.MAX_ATTR_LABEL_LENGTH,
                true,
                violations);
        if (request.type() == null) {
            violations.add(new FieldViolation("/type", "Attribute type is required.", "REQUIRED"));
        }
        UUID attributeId = UUID.randomUUID();
        List<AttributeValue> initialValues =
                validateInitialValues(tenantId, attributeId, request.values(), now, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Attribute validation failed.", violations);
        }

        AttributeDefinition definition = new AttributeDefinition(
                attributeId,
                tenantId,
                code,
                label,
                request.type(),
                Boolean.TRUE.equals(request.filterable()),
                Boolean.TRUE.equals(request.variantAxis()),
                1L,
                now,
                now);
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            try {
                attributeRepository.insertAttribute(definition);
                for (AttributeValue val : initialValues) {
                    attributeRepository.insertAttributeValue(val);
                }
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("An attribute with this code already exists in this workspace.");
            }
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "ATTRIBUTE_CREATED",
                    "attribute:" + attributeId,
                    Map.of(
                            "code", definition.code(),
                            "variantAxis", definition.variantAxis(),
                            "valueCount", initialValues.size()),
                    now);
            return toResponse(definition, initialValues);
        });
    }

    public AttributeValueResponse addAttributeValue(
            AuthenticatedActor actor, UUID tenantId, UUID attributeId, CreateAttributeValueRequest request) {
        Objects.requireNonNull(attributeId, "attributeId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        Instant now = clock.instant();
        List<FieldViolation> violations = new ArrayList<>();
        AttributeValue value =
                validateSingleValue(tenantId, attributeId, request, "/code", "/label", "/sortOrder", now, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Attribute value validation failed.", violations);
        }
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            attributeRepository
                    .lockAttributeById(tenantId, attributeId)
                    .orElseThrow(() -> CommerceOsException.notFound("Attribute was not found."));
            try {
                attributeRepository.insertAttributeValue(value);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict(
                        "An attribute value with this code already exists for this attribute.");
            }
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "ATTRIBUTE_VALUE_CREATED",
                    "attribute_value:" + value.id(),
                    Map.of("attributeId", attributeId.toString(), "code", value.code()),
                    now);
            return toValueResponse(value);
        });
    }

    private static List<AttributeValue> validateInitialValues(
            UUID tenantId,
            UUID attributeId,
            List<CreateAttributeValueRequest> rawValues,
            Instant now,
            List<FieldViolation> violations) {
        if (rawValues == null || rawValues.isEmpty()) {
            return List.of();
        }
        List<AttributeValue> parsed = new ArrayList<>(rawValues.size());
        Set<String> seenCodes = new LinkedHashSet<>();
        for (int i = 0; i < rawValues.size(); i++) {
            CreateAttributeValueRequest item = rawValues.get(i);
            String ptr = "/values/" + i;
            if (item == null) {
                violations.add(new FieldViolation(ptr, "Attribute value entry must not be null.", "REQUIRED"));
                continue;
            }
            AttributeValue val = validateSingleValue(
                    tenantId, attributeId, item, ptr + "/code", ptr + "/label", ptr + "/sortOrder", now, violations);
            if (val.code() != null && !seenCodes.add(val.code())) {
                violations.add(new FieldViolation(
                        ptr + "/code", "Duplicate option value code: " + val.code(), "DUPLICATE_CODE"));
            }
            parsed.add(val);
        }
        return List.copyOf(parsed);
    }

    private static AttributeValue validateSingleValue(
            UUID tenantId,
            UUID attributeId,
            CreateAttributeValueRequest request,
            String codePtr,
            String labelPtr,
            String sortPtr,
            Instant now,
            List<FieldViolation> violations) {
        String valCode =
                VariantInputPolicy.normalizeAttributeOrValueCode(request.code(), codePtr, "Option value", violations);
        String valLabel = CatalogInputPolicy.normalizeSingleLineText(
                request.label(),
                labelPtr,
                "Option value label",
                VariantInputPolicy.MAX_ATTR_LABEL_LENGTH,
                true,
                violations);
        int sortOrder = request.sortOrder() == null ? 0 : request.sortOrder();
        if (sortOrder < 0) {
            violations.add(new FieldViolation(sortPtr, "Sort order must be >= 0.", "OUT_OF_RANGE"));
            sortOrder = 0;
        }
        return new AttributeValue(
                UUID.randomUUID(),
                tenantId,
                attributeId,
                valCode == null ? "invalid" : valCode,
                valLabel == null ? "invalid" : valLabel,
                sortOrder,
                1L,
                now,
                now);
    }

    private void recordAudit(
            UUID tenantId,
            UUID actorUserId,
            String action,
            String resource,
            Map<String, Object> metadata,
            Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                resource,
                AuditResult.SUCCESS,
                metadata,
                now,
                MDC.get("traceId")));
    }

    private static AttributeResponse toResponse(AttributeDefinition def, List<AttributeValue> values) {
        return new AttributeResponse(
                def.id(),
                def.code(),
                def.label(),
                def.type(),
                def.filterable(),
                def.variantAxis(),
                values.stream().map(AttributeService::toValueResponse).toList(),
                def.version(),
                def.createdAt(),
                def.updatedAt());
    }

    private static AttributeValueResponse toValueResponse(AttributeValue v) {
        return new AttributeValueResponse(v.id(), v.code(), v.label(), v.sortOrder(), v.version());
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw CommerceOsException.validationFailed(
                    "Page size limit is out of bounds.",
                    List.of(new FieldViolation(
                            "/limit", "Limit must be between 1 and " + MAX_PAGE_SIZE + ".", "OUT_OF_RANGE")));
        }
        return limit;
    }
}
