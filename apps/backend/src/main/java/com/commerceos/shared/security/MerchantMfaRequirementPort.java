package com.commerceos.shared.security;

import java.util.UUID;

/**
 * SPI port allowing {@code identity} to evaluate dynamic membership-driven mandatory MFA rules
 * across a merchant user's active tenant memberships without introducing module cycles.
 */
public interface MerchantMfaRequirementPort {

    boolean requiresMandatoryMfa(UUID merchantUserId);
}
