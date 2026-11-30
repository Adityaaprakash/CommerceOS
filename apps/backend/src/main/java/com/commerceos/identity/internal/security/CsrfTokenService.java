package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthenticatedActor;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

/**
 * Cryptographic synchronizer CSRF token service binding tokens via HMAC-SHA256 to either the
 * authenticated session ({@code auth:<audience>:<sessionId>:<authState>}) or the pre-auth browser
 * binding cookie ({@code pre:<audience>:<preAuthId>}). Session rotation invalidates prior tokens.
 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class CsrfTokenService {

    public static final String CSRF_HEADER_NAME = "X-CSRF-Token";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int MIN_KEY_BYTES = 32;

    private final AuthProperties properties;

    public CsrfTokenService(AuthProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    public String issueForSession(AuthenticatedActor actor) {
        Objects.requireNonNull(actor, "actor must not be null");
        String nonce = TokenDigest.generateOpaqueToken();
        String binding = sessionBinding(
                actor.audience(),
                actor.sessionId().toString(),
                actor.authState().name());
        return nonce + "." + sign(binding, nonce);
    }

    public String issueForPreAuth(AuthAudience audience, String preAuthBindingId) {
        if (preAuthBindingId == null || preAuthBindingId.isBlank()) {
            throw new IllegalArgumentException("preAuthBindingId must not be blank");
        }
        String nonce = TokenDigest.generateOpaqueToken();
        String binding = preAuthBinding(audience, preAuthBindingId);
        return nonce + "." + sign(binding, nonce);
    }

    public boolean verifyForSession(AuthenticatedActor actor, String candidateToken) {
        if (actor == null) {
            return false;
        }
        String binding = sessionBinding(
                actor.audience(),
                actor.sessionId().toString(),
                actor.authState().name());
        return verifySignedToken(binding, candidateToken);
    }

    public boolean verifyForPreAuth(AuthAudience audience, String preAuthBindingId, String candidateToken) {
        if (preAuthBindingId == null || preAuthBindingId.isBlank()) {
            return false;
        }
        return verifySignedToken(preAuthBinding(audience, preAuthBindingId), candidateToken);
    }

    private boolean verifySignedToken(String binding, String candidateToken) {
        if (candidateToken == null || candidateToken.isBlank()) {
            return false;
        }
        int dotIndex = candidateToken.indexOf('.');
        if (dotIndex <= 0 || dotIndex >= candidateToken.length() - 1) {
            return false;
        }
        String nonce = candidateToken.substring(0, dotIndex);
        String suppliedMac = candidateToken.substring(dotIndex + 1);
        String expectedMac = sign(binding, nonce);
        return TokenDigest.constantTimeEquals(expectedMac, suppliedMac);
    }

    private String sign(String binding, String nonce) {
        byte[] keyBytes = resolveKeyBytes();
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(keyBytes, HMAC_ALGORITHM));
            byte[] sig = mac.doFinal((binding + ":" + nonce).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to sign CSRF token", ex);
        }
    }

    private byte[] resolveKeyBytes() {
        String encodedKey = properties.csrfHmacKey();
        if (encodedKey == null || encodedKey.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "CSRF HMAC key is not configured.");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encodedKey.trim());
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "CSRF HMAC key configuration is invalid.");
        }
        if (decoded.length < MIN_KEY_BYTES) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "CSRF HMAC key must be at least 256 bits.");
        }
        return decoded;
    }

    private static String sessionBinding(AuthAudience audience, String sessionId, String authState) {
        return "auth:" + audience.name() + ":" + sessionId + ":" + authState;
    }

    private static String preAuthBinding(AuthAudience audience, String preAuthBindingId) {
        return "pre:" + audience.name() + ":" + preAuthBindingId;
    }
}
