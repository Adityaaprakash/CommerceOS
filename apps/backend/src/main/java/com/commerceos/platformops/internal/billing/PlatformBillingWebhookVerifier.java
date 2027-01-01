package com.commerceos.platformops.internal.billing;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Constant-time HMAC-SHA256 verifier for raw CommerceOS platform billing webhook bytes.
 * Uses strictly {@code commerceos.billing.razorpay.webhook-secret} (and optional previous
 * secret during rotation grace). Never references merchant commerce webhook secrets.
 */
@Component
public class PlatformBillingWebhookVerifier {

    private static final Pattern HEX64 = Pattern.compile("^[0-9a-fA-F]{64}$");

    public boolean isValidSignatureFormat(String signatureHeader) {
        return signatureHeader != null && HEX64.matcher(signatureHeader.trim()).matches();
    }

    public boolean verifyWithRotation(
            String primarySecret, String previousSecret, byte[] rawBodyBytes, String providedSignatureHex) {
        if (rawBodyBytes == null || !isValidSignatureFormat(providedSignatureHex)) {
            return false;
        }
        if (verifyRawBytes(primarySecret, rawBodyBytes, providedSignatureHex)) {
            return true;
        }
        return previousSecret != null
                && !previousSecret.isBlank()
                && verifyRawBytes(previousSecret, rawBodyBytes, providedSignatureHex);
    }

    public boolean verifyRawBytes(String webhookSecret, byte[] rawBodyBytes, String providedSignatureHex) {
        if (webhookSecret == null
                || webhookSecret.isBlank()
                || rawBodyBytes == null
                || !isValidSignatureFormat(providedSignatureHex)) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal(rawBodyBytes);
            byte[] actual = HexFormat.of().parseHex(providedSignatureHex.trim().toLowerCase(Locale.ROOT));
            return MessageDigest.isEqual(expected, actual);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            return false;
        }
    }
}
