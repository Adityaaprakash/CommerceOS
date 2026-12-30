package com.commerceos.tenancy.application;

import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Narrow exported facade allowing downstream modules (such as storefront draft preview)
 * to verify HMAC-signed internal ingress host headers without accessing tenancy internals
 * or bypassing {@code TenantHostResolver} publication rules on public endpoints.
 */
@Service
public class SignedHostVerificationService {

    private final InternalHostSignatureVerifier signatureVerifier;

    public SignedHostVerificationService(InternalHostSignatureVerifier signatureVerifier) {
        this.signatureVerifier = Objects.requireNonNull(signatureVerifier, "signatureVerifier must not be null");
    }

    public boolean verify(
            String method, String requestUriPath, String rawHost, String rawTimestamp, String rawSignature) {
        return signatureVerifier.verify(method, requestUriPath, rawHost, rawTimestamp, rawSignature);
    }
}
