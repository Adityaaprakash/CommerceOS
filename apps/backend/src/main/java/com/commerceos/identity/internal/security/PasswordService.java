package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthAudience;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Audience-aware Argon2id password validation, hashing, upgrade detection, and equivalent dummy-work
 * timing balance for missing accounts. Never truncates or silently alters valid user passphrases.
 */
@Service
public class PasswordService {

    public static final int MAX_PASSWORD_LENGTH = 128;
    public static final int SHOPPER_MIN_LENGTH = 8;
    public static final int PRIVILEGED_MIN_LENGTH = 12;

    private static final Set<String> COMMON_BREACHED_PASSWORDS = Set.of(
            "password",
            "password123",
            "password1234",
            "12345678",
            "123456789",
            "1234567890",
            "123456789012",
            "qwerty123456",
            "letmein12345",
            "admin1234567",
            "welcome12345",
            "commerceos123");

    private final Argon2PasswordEncoder encoder;
    private volatile String lazyDummyHash;

    public PasswordService(AuthProperties properties) {
        AuthProperties.PasswordProperties cfg = Objects.requireNonNull(properties, "properties must not be null")
                .password();
        this.encoder = new Argon2PasswordEncoder(
                cfg.saltLength(), cfg.hashLength(), cfg.parallelism(), cfg.memoryKb(), cfg.iterations());
    }

    public void validateNewPassword(AuthAudience audience, String rawPassword, String normalizedEmail) {
        if (rawPassword == null || rawPassword.isBlank()) {
            throw validationError("Password is required.");
        }
        if (rawPassword.indexOf('\0') >= 0) {
            throw validationError("Password contains invalid null byte.");
        }
        int minLength = audience == AuthAudience.SHOPPER ? SHOPPER_MIN_LENGTH : PRIVILEGED_MIN_LENGTH;
        if (rawPassword.length() < minLength || rawPassword.length() > MAX_PASSWORD_LENGTH) {
            throw validationError(
                    "Password length must be between " + minLength + " and " + MAX_PASSWORD_LENGTH + " characters.");
        }
        String lowered = rawPassword.toLowerCase(Locale.ROOT);
        if (COMMON_BREACHED_PASSWORDS.contains(lowered)) {
            throw validationError("Password appears on known common breached-password lists.");
        }
        if (normalizedEmail != null && !normalizedEmail.isBlank() && lowered.equals(normalizedEmail)) {
            throw validationError("Password must not equal email address.");
        }
    }

    public void validateLoginInputBounds(String rawPassword) {
        if (rawPassword == null || rawPassword.isEmpty() || rawPassword.length() > MAX_PASSWORD_LENGTH) {
            throw CommerceOsException.validationFailed(
                    "Password bounds violated.",
                    List.of(new FieldViolation("/password", "Password must be 1 to 128 characters.", "INVALID_SIZE")));
        }
        if (rawPassword.indexOf('\0') >= 0) {
            throw CommerceOsException.validationFailed(
                    "Password invalid.",
                    List.of(new FieldViolation(
                            "/password", "Password contains invalid control bytes.", "INVALID_CHAR")));
        }
    }

    public String hash(String rawPassword) {
        return encoder.encode(rawPassword);
    }

    public boolean matches(String rawPassword, String encodedHash) {
        if (rawPassword == null || rawPassword.length() > MAX_PASSWORD_LENGTH || encodedHash == null) {
            return false;
        }
        if (!encodedHash.startsWith("$argon2id$v=")) {
            performEquivalentDummyWork(rawPassword);
            return false;
        }
        return encoder.matches(rawPassword, encodedHash);
    }

    public void performEquivalentDummyWork(String candidatePassword) {
        String candidate = candidatePassword == null || candidatePassword.isEmpty() ? "dummy" : candidatePassword;
        if (candidate.length() > MAX_PASSWORD_LENGTH) {
            return;
        }
        encoder.matches(candidate, dummyHash());
    }

    public boolean needsUpgrade(String encodedHash) {
        return encodedHash != null && encodedHash.startsWith("$argon2id$v=") && encoder.upgradeEncoding(encodedHash);
    }

    private String dummyHash() {
        String existing = this.lazyDummyHash;
        if (existing != null) {
            return existing;
        }
        String computed = encoder.encode(TokenDigest.generateOpaqueToken());
        this.lazyDummyHash = computed;
        return computed;
    }

    private static CommerceOsException validationError(String message) {
        return CommerceOsException.validationFailed(
                "Password does not satisfy security policy.",
                List.of(new FieldViolation("/password", message, "PASSWORD_POLICY")));
    }
}
