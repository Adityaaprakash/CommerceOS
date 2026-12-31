package com.commerceos.tenancy.application;

import java.util.List;

/**
 * Bounded, DNS-only routing-target resolution port checking {@code CNAME}, {@code A}, and
 * {@code AAAA} records for custom-domain ingress readiness without arbitrary outbound HTTP calls.
 */
public interface DnsRoutingTargetResolverPort {

    enum RoutingLookupStatus {
        FOUND,
        NOT_FOUND,
        TIMEOUT,
        SERVFAIL,
        UNAVAILABLE
    }

    record DnsRoutingRecords(
            String queriedHost,
            RoutingLookupStatus status,
            List<String> cnameTargets,
            List<String> ipv4Addresses,
            List<String> ipv6Addresses) {

        public DnsRoutingRecords {
            cnameTargets = cnameTargets == null ? List.of() : List.copyOf(cnameTargets);
            ipv4Addresses = ipv4Addresses == null ? List.of() : List.copyOf(ipv4Addresses);
            ipv6Addresses = ipv6Addresses == null ? List.of() : List.copyOf(ipv6Addresses);
        }

        public static DnsRoutingRecords ofStatus(String host, RoutingLookupStatus status) {
            return new DnsRoutingRecords(host, status, List.of(), List.of(), List.of());
        }
    }

    DnsRoutingRecords lookupRoutingRecords(String normalizedHost);
}
