package com.commerceos.customers.application;

import com.commerceos.customers.application.CustomerDtos.MerchantCustomerDetailResponse;
import com.commerceos.customers.application.CustomerDtos.MerchantCustomerPageResponse;
import com.commerceos.customers.application.CustomerDtos.MerchantCustomerSummaryResponse;
import com.commerceos.customers.domain.CustomerInputPolicy;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.customers.internal.persistence.CustomerAddressJdbcRepository;
import com.commerceos.customers.internal.persistence.CustomerCursorCodec;
import com.commerceos.customers.internal.persistence.CustomerJdbcRepository;
import com.commerceos.identity.application.ShopperIdentityPort;
import com.commerceos.identity.application.ShopperIdentityPort.ShopperIdentityView;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Merchant-scoped read service for searching the tenant customer directory and inspecting
 * operational customer summaries without leaking raw delivery address books or cross-tenant data.
 */
@Service
public class MerchantCustomerDirectoryService {

    public static final int DEFAULT_PAGE_LIMIT = 20;
    public static final int MAX_PAGE_LIMIT = 100;
    private static final String CURSOR_SCOPE = "MERCHANT_CUSTOMERS";

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CustomerJdbcRepository customerRepository;
    private final CustomerAddressJdbcRepository addressRepository;
    private final ShopperIdentityPort shopperIdentityPort;
    private final CustomerCursorCodec cursorCodec;

    public MerchantCustomerDirectoryService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            CustomerJdbcRepository customerRepository,
            CustomerAddressJdbcRepository addressRepository,
            ShopperIdentityPort shopperIdentityPort,
            CustomerCursorCodec cursorCodec) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.customerRepository = Objects.requireNonNull(customerRepository, "customerRepository must not be null");
        this.addressRepository = Objects.requireNonNull(addressRepository, "addressRepository must not be null");
        this.shopperIdentityPort = Objects.requireNonNull(shopperIdentityPort, "shopperIdentityPort must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
    }

    public MerchantCustomerPageResponse listCustomers(
            AuthenticatedActor actor, UUID tenantId, String rawQuery, String cursor, Integer limitParam) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CUSTOMER_VIEW);

        int limit = resolveLimit(limitParam);
        List<FieldViolation> violations = new ArrayList<>();
        String normalizedQuery = CustomerInputPolicy.normalizeSearchQuery(rawQuery, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid customer search query.", violations);
        }

        String filterFingerprint = "q:" + (normalizedQuery == null ? "" : normalizedQuery);
        DecodedCursor decoded = cursorCodec.decodeAndVerify(cursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<CustomerRecord> rows =
                    customerRepository.searchDirectory(tenantId, normalizedQuery, decoded, limit + 1);
            boolean hasMore = rows.size() > limit;
            List<CustomerRecord> pageRows = hasMore ? rows.subList(0, limit) : rows;

            List<UUID> customerIds = pageRows.stream().map(CustomerRecord::id).toList();
            List<UUID> shopperIds = pageRows.stream()
                    .map(CustomerRecord::shopperIdentityId)
                    .filter(Objects::nonNull)
                    .toList();

            Map<UUID, Integer> addressCounts = addressRepository.countByCustomerIds(tenantId, customerIds);
            Map<UUID, ShopperIdentityView> identityMap = shopperIdentityPort.findShoppersByIds(tenantId, shopperIds);

            List<MerchantCustomerSummaryResponse> items = pageRows.stream()
                    .map(c -> toSummary(c, identityMap, addressCounts))
                    .toList();

            String nextCursor = null;
            if (hasMore && !pageRows.isEmpty()) {
                CustomerRecord last = pageRows.get(pageRows.size() - 1);
                nextCursor = cursorCodec.encode(tenantId, CURSOR_SCOPE, filterFingerprint, last.createdAt(), last.id());
            }
            return new MerchantCustomerPageResponse(items, nextCursor, hasMore);
        });
    }

    public MerchantCustomerDetailResponse getCustomer(AuthenticatedActor actor, UUID tenantId, UUID customerId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CUSTOMER_VIEW);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            CustomerRecord customer = customerRepository
                    .findById(tenantId, customerId)
                    .orElseThrow(() -> CommerceOsException.notFound("Customer was not found."));
            int addressCount = addressRepository.countByCustomer(tenantId, customer.id());
            boolean emailVerified = !customer.isAnonymized()
                    && customer.shopperIdentityId() != null
                    && shopperIdentityPort
                            .findShopperById(tenantId, customer.shopperIdentityId())
                            .map(ShopperIdentityView::emailVerified)
                            .orElse(false);

            String email = customer.isAnonymized() ? null : customer.normalizedEmail();
            String phone = customer.isAnonymized() ? null : customer.phone();
            return new MerchantCustomerDetailResponse(
                    customer.id(),
                    customer.displayName(),
                    email,
                    phone,
                    customer.status(),
                    emailVerified,
                    customer.marketingConsent(),
                    addressCount,
                    customer.anonymizedAt(),
                    customer.version(),
                    customer.createdAt(),
                    customer.updatedAt());
        });
    }

    private static MerchantCustomerSummaryResponse toSummary(
            CustomerRecord c, Map<UUID, ShopperIdentityView> identityMap, Map<UUID, Integer> addressCounts) {
        boolean anonymized = c.isAnonymized();
        boolean verified = !anonymized
                && c.shopperIdentityId() != null
                && OptionalView.isVerified(identityMap.get(c.shopperIdentityId()));
        String emailMasked = anonymized ? null : CustomerInputPolicy.maskEmail(c.normalizedEmail());
        String phoneMasked = anonymized ? null : maskPhone(c.phone());
        return new MerchantCustomerSummaryResponse(
                c.id(),
                c.displayName(),
                emailMasked,
                phoneMasked,
                c.status(),
                verified,
                c.marketingConsent(),
                addressCounts.getOrDefault(c.id(), 0),
                c.anonymizedAt(),
                c.version(),
                c.createdAt(),
                c.updatedAt());
    }

    private static String maskPhone(String phone) {
        if (phone == null || phone.length() < 4) {
            return phone == null ? null : "****";
        }
        return "******" + phone.substring(phone.length() - 4);
    }

    static int resolveLimit(Integer limitParam) {
        if (limitParam == null) {
            return DEFAULT_PAGE_LIMIT;
        }
        if (limitParam < 1 || limitParam > MAX_PAGE_LIMIT) {
            throw CommerceOsException.validationFailed(
                    "Invalid page limit.",
                    List.of(new FieldViolation(
                            "/limit", "Page limit must be between 1 and " + MAX_PAGE_LIMIT + ".", "OUT_OF_RANGE")));
        }
        return limitParam;
    }

    private static final class OptionalView {
        private static boolean isVerified(ShopperIdentityView view) {
            return view != null && view.emailVerified();
        }
    }
}
