package com.commerceos.tenancy.application;

import java.util.List;
import java.util.Objects;

/**
 * Injectable, bounded DNS TXT lookup port used exclusively for custom-domain ownership proof.
 * Implementations MUST enforce explicit timeouts, bound response sizes, avoid shell commands,
 * and never run HTTP-based ownership verification.
 */
public interface DnsTxtResolverPort {

    DnsTxtLookupResult lookupTxtRecords(String recordName);

    enum DnsLookupStatus {
        FOUND,
        NOT_FOUND,
        TIMEOUT,
        SERVFAIL,
        UNAVAILABLE
    }

    record DnsTxtLookupResult(String recordName, DnsLookupStatus status, List<String> txtValues) {
        public DnsTxtLookupResult {
            Objects.requireNonNull(recordName, "recordName must not be null");
            Objects.requireNonNull(status, "status must not be null");
            txtValues = txtValues == null ? List.of() : List.copyOf(txtValues);
        }

        public static DnsTxtLookupResult found(String recordName, List<String> txtValues) {
            return new DnsTxtLookupResult(recordName, DnsLookupStatus.FOUND, txtValues);
        }

        public static DnsTxtLookupResult ofStatus(String recordName, DnsLookupStatus status) {
            return new DnsTxtLookupResult(recordName, status, List.of());
        }
    }
}
