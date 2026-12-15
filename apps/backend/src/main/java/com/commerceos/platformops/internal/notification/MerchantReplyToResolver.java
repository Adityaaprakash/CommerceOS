package com.commerceos.platformops.internal.notification;

import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Resolves and strictly validates a merchant's {@code Reply-To} address from authoritative
 * tenant-scoped {@code tenant_settings}. Rejects header injection, malformed syntax, and
 * sender-identity spoofing, falling back safely to {@code null} when no valid Reply-To is set.
 */
@Component
public class MerchantReplyToResolver {

    private static final Logger log = LoggerFactory.getLogger(MerchantReplyToResolver.class);
    private static final Pattern STRICT_EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+$");

    private final TenantDirectory tenantDirectory;

    public MerchantReplyToResolver(TenantDirectory tenantDirectory) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
    }

    public ResolvedReplyTo resolveForCurrentTenant(UUID tenantId, String verifiedFromAddress) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Optional<PublicTenantProfile> profileOpt = tenantDirectory.findPublicTenantProfile(tenantId);
        if (profileOpt.isEmpty()) {
            return new ResolvedReplyTo(null, null);
        }
        PublicTenantProfile profile = profileOpt.get();
        if (!tenantId.equals(profile.tenantId())) {
            throw new IllegalStateException("Tenant profile mismatch during Reply-To resolution");
        }

        String validated = validateSafeReplyTo(profile.supportEmail(), verifiedFromAddress, tenantId);
        return new ResolvedReplyTo(validated, extractDomain(validated));
    }

    static String validateSafeReplyTo(String rawEmail, String verifiedFromAddress, UUID tenantIdForLog) {
        if (rawEmail == null || rawEmail.isBlank()) {
            return null;
        }
        if (containsForbiddenHeaderChar(rawEmail)) {
            log.warn("Rejected unsafe merchant Reply-To syntax for tenantId={}", tenantIdForLog);
            return null;
        }
        String normalized = rawEmail.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > 320
                || !STRICT_EMAIL_PATTERN.matcher(normalized).matches()) {
            log.warn("Rejected invalid merchant Reply-To format for tenantId={}", tenantIdForLog);
            return null;
        }
        if (verifiedFromAddress != null && normalized.equalsIgnoreCase(verifiedFromAddress.trim())) {
            return null;
        }
        return normalized;
    }

    private static boolean containsForbiddenHeaderChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (isDisallowedChar(ch)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDisallowedChar(char ch) {
        return ch == '\r' || ch == '\n' || ch == '\0' || ch == '<' || ch == '>' || Character.isISOControl(ch);
    }

    private static String extractDomain(String email) {
        if (email == null) {
            return null;
        }
        int at = email.indexOf('@');
        return at > 0 && at < email.length() - 1 ? email.substring(at + 1) : null;
    }

    public record ResolvedReplyTo(String replyToAddress, String replyToDomain) {}
}
