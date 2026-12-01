package com.commerceos.tenancy.internal.security;

import com.commerceos.shared.security.IpCidrMatcher;
import java.util.List;

/**
 * Compatibility facade inside {@code tenancy} delegating to shared {@link IpCidrMatcher}.
 */
public final class CidrMatcher {

    private final IpCidrMatcher delegate;

    private CidrMatcher(IpCidrMatcher delegate) {
        this.delegate = delegate;
    }

    public static CidrMatcher parse(List<String> cidrs) {
        return new CidrMatcher(IpCidrMatcher.parse(cidrs));
    }

    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    public boolean matches(String remoteAddr) {
        return delegate.matches(remoteAddr);
    }

    public static void validateCidrsOrThrow(List<String> cidrs) {
        IpCidrMatcher.validateCidrsOrThrow(cidrs);
    }
}
