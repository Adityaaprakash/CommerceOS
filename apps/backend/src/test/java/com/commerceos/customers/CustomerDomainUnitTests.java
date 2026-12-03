package com.commerceos.customers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.customers.domain.CustomerInputPolicy;
import com.commerceos.customers.domain.CustomerLifecycleStatus;
import com.commerceos.customers.domain.CustomerPrivacyPolicy;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.customers.domain.GuestOrderLinkingPolicy;
import com.commerceos.customers.domain.GuestOrderLinkingPolicy.LinkingEvaluation;
import com.commerceos.customers.domain.GuestOrderLinkingPolicy.RejectionReason;
import com.commerceos.customers.domain.PrivacyRequestType;
import com.commerceos.customers.internal.persistence.CustomerCursorCodec;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure domain and unit verification for Phase 4D customer normalization, India addresses, guest
 * order linking eligibility rules, privacy hashing, and HMAC cursor binding.
 */
class CustomerDomainUnitTests {

    @Test
    void normalizesIndianPhoneNumbersAndUnicodeDisplayNamesCleanly() {
        List<FieldViolation> violations = new ArrayList<>();
        assertThat(CustomerInputPolicy.normalizePhone("+91 98765-43210", "/phone", true, violations))
                .isEqualTo("9876543210");
        assertThat(CustomerInputPolicy.normalizePhone("09876543210", "/phone", true, violations))
                .isEqualTo("9876543210");
        assertThat(CustomerInputPolicy.normalizePhone("91 9123456789", "/phone", true, violations))
                .isEqualTo("9123456789");

        String indianUnicodeName = "आर्यन शर्मा / Arjun-Kumar";
        assertThat(CustomerInputPolicy.normalizeDisplayName(indianUnicodeName, "/displayName", true, violations))
                .isEqualTo(indianUnicodeName);
        assertThat(violations).isEmpty();
    }

    @Test
    void rejectsInvalidPhonePinStateCountryAndBidiControlInjection() {
        List<FieldViolation> violations = new ArrayList<>();
        CustomerInputPolicy.normalizePhone("5876543210", "/phone", true, violations);
        CustomerInputPolicy.normalizePostalCode("060001", "/postalCode", violations);
        CustomerInputPolicy.normalizeStateCode("ZZ", "/stateCode", violations);
        CustomerInputPolicy.normalizeCountryCode("US", "/country", violations);
        CustomerInputPolicy.normalizeDisplayName("Evil\u202EName", "/displayName", true, violations);

        assertThat(violations)
                .extracting(FieldViolation::code)
                .containsExactly(
                        "INVALID_PHONE",
                        "INVALID_POSTAL_CODE",
                        "INVALID_STATE_CODE",
                        "INVALID_COUNTRY",
                        "INVALID_CHARACTERS");
    }

    @Test
    void enforcesGuestOrderLinkingRequiresVerifiedMatchingSameTenantCustomer() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID shopperId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-01T10:00:00Z");

        CustomerRecord activeCustomer = new CustomerRecord(
                customerId,
                tenantA,
                shopperId,
                "arjun@kitroom.example",
                "Arjun",
                "9876543210",
                CustomerLifecycleStatus.ACTIVE,
                true,
                null,
                1L,
                now,
                now);

        LinkingEvaluation ok = GuestOrderLinkingPolicy.evaluate(
                tenantA,
                activeCustomer,
                tenantA,
                "arjun@kitroom.example",
                true,
                true,
                "  ARJUN@kitroom.example ",
                null,
                false);
        assertThat(ok.eligible()).isTrue();
        assertThat(ok.reason()).isEqualTo(RejectionReason.NONE);

        LinkingEvaluation unverified = GuestOrderLinkingPolicy.evaluate(
                tenantA,
                activeCustomer,
                tenantA,
                "arjun@kitroom.example",
                false,
                true,
                "arjun@kitroom.example",
                null,
                false);
        assertThat(unverified.eligible()).isFalse();
        assertThat(unverified.reason()).isEqualTo(RejectionReason.EMAIL_NOT_VERIFIED);

        LinkingEvaluation crossTenant = GuestOrderLinkingPolicy.evaluate(
                tenantA,
                activeCustomer,
                tenantB,
                "arjun@kitroom.example",
                true,
                true,
                "arjun@kitroom.example",
                null,
                false);
        assertThat(crossTenant.eligible()).isFalse();
        assertThat(crossTenant.reason()).isEqualTo(RejectionReason.TENANT_MISMATCH);

        LinkingEvaluation alreadyLinkedElsewhere = GuestOrderLinkingPolicy.evaluate(
                tenantA,
                activeCustomer,
                tenantA,
                "arjun@kitroom.example",
                true,
                true,
                "arjun@kitroom.example",
                UUID.randomUUID(),
                false);
        assertThat(alreadyLinkedElsewhere.eligible()).isFalse();
        assertThat(alreadyLinkedElsewhere.reason()).isEqualTo(RejectionReason.EXISTING_CUSTOMER_CONFLICT);

        LinkingEvaluation historicallyExcluded = GuestOrderLinkingPolicy.evaluate(
                tenantA,
                activeCustomer,
                tenantA,
                "arjun@kitroom.example",
                true,
                true,
                "arjun@kitroom.example",
                null,
                true);
        assertThat(historicallyExcluded.eligible()).isFalse();
        assertThat(historicallyExcluded.reason()).isEqualTo(RejectionReason.HISTORICAL_ORDER_EXCLUDED);

        CustomerRecord anonymized = new CustomerRecord(
                customerId,
                tenantA,
                shopperId,
                null,
                CustomerPrivacyPolicy.ANONYMIZED_DISPLAY_NAME,
                null,
                CustomerLifecycleStatus.ANONYMIZED,
                false,
                now,
                2L,
                now,
                now);
        LinkingEvaluation anonEval = GuestOrderLinkingPolicy.evaluate(
                tenantA,
                anonymized,
                tenantA,
                "arjun@kitroom.example",
                true,
                true,
                "arjun@kitroom.example",
                null,
                false);
        assertThat(anonEval.eligible()).isFalse();
        assertThat(anonEval.reason()).isEqualTo(RejectionReason.CUSTOMER_NOT_ELIGIBLE);
    }

    @Test
    void bindsHmacCursorsToTenantScopeAndFilterAndHidesRequesterPiiInAuditMeta() {
        byte[] keyBytes = new byte[32];
        for (int i = 0; i < keyBytes.length; i++) {
            keyBytes[i] = (byte) (i + 7);
        }
        String keyB64 = Base64.getEncoder().encodeToString(keyBytes);
        CustomerCursorCodec codec = new CustomerCursorCodec(keyB64, true);

        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID rowId = UUID.randomUUID();
        Instant ts = Instant.parse("2026-12-01T10:15:30Z");

        String token = codec.encode(tenantA, "MERCHANT_CUSTOMERS", "q:arjun", ts, rowId);
        DecodedCursor decoded = codec.decodeAndVerify(token, tenantA, "MERCHANT_CUSTOMERS", "q:arjun");
        assertThat(decoded.id()).isEqualTo(rowId);
        assertThat(decoded.timestamp()).isEqualTo(ts);

        assertThatThrownBy(() -> codec.decodeAndVerify(token, tenantB, "MERCHANT_CUSTOMERS", "q:arjun"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> codec.decodeAndVerify(token, tenantA, "MERCHANT_CUSTOMERS", "q:other"))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> codec.decodeAndVerify(token + "tamper", tenantA, "MERCHANT_CUSTOMERS", "q:arjun"))
                .isInstanceOf(CommerceOsException.class);

        String h1 = CustomerPrivacyPolicy.computeSubmissionRequestHash(
                rowId, PrivacyRequestType.DELETE, "", codec::hmacHex);
        String h2 = CustomerPrivacyPolicy.computeSubmissionRequestHash(
                rowId, PrivacyRequestType.EXPORT, "", codec::hmacHex);
        assertThat(h1).isNotEqualTo(h2).hasSize(64);

        String ref1 = CustomerPrivacyPolicy.computeRequesterRefHash(tenantA, rowId, codec::hmacHex);
        String ref2 = CustomerPrivacyPolicy.computeRequesterRefHash(tenantB, rowId, codec::hmacHex);
        assertThat(ref1).hasSize(64).isNotEqualTo(ref2);
    }

    @Test
    void enforcesMinimumSearchLengthAndSafePhoneInferenceBounds() {
        List<FieldViolation> shortViolations = new ArrayList<>();
        assertThat(CustomerInputPolicy.normalizeSearchQuery("98", shortViolations))
                .isNull();
        assertThat(shortViolations).extracting(FieldViolation::code).containsExactly("MIN_LENGTH");

        List<FieldViolation> okViolations = new ArrayList<>();
        assertThat(CustomerInputPolicy.normalizeSearchQuery("Rohan", okViolations))
                .isEqualTo("rohan");
        assertThat(okViolations).isEmpty();

        assertThat(CustomerInputPolicy.normalizeExactSearchPhoneOrNull("+91 98765-01234"))
                .isEqualTo("9876501234");
        assertThat(CustomerInputPolicy.normalizeExactSearchPhoneOrNull("87650")).isNull();
        assertThat(CustomerInputPolicy.normalizeSearchLast4PhoneOrNull("1234")).isEqualTo("1234");
        assertThat(CustomerInputPolicy.normalizeSearchLast4PhoneOrNull("87650")).isNull();
    }
}
