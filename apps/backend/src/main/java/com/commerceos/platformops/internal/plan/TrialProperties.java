package com.commerceos.platformops.internal.plan;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Server-controlled initial trial configuration aligned with {@code BR-SAAS-01}.
 * Client callers can never override plan code, trial duration, or subscription state.
 * Note: commercial tier/pricing/trial terms remain provisional pending {@code R-02}.
 */
@ConfigurationProperties(prefix = "commerceos.trial")
public record TrialProperties(String defaultPlanCode, int durationDays) {

    @ConstructorBinding
    public TrialProperties {
        defaultPlanCode = (defaultPlanCode == null || defaultPlanCode.isBlank()) ? "STARTER" : defaultPlanCode.trim();
        if (durationDays == 0) {
            durationDays = 14;
        }
    }
}
