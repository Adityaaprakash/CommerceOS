package com.commerceos.platformops.internal.plan;

import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Fails startup closed if server-controlled trial defaults are invalid or unbounded.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TrialProperties.class)
public class TrialStartupValidator implements InitializingBean {

    private static final int MIN_TRIAL_DAYS = 1;
    private static final int MAX_TRIAL_DAYS = 90;

    private final TrialProperties properties;

    public TrialStartupValidator(TrialProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        if (properties.defaultPlanCode() == null || properties.defaultPlanCode().isBlank()) {
            throw new IllegalStateException("commerceos.trial.default-plan-code must not be blank");
        }
        if (properties.durationDays() < MIN_TRIAL_DAYS || properties.durationDays() > MAX_TRIAL_DAYS) {
            throw new IllegalStateException(
                    "commerceos.trial.duration-days must be between " + MIN_TRIAL_DAYS + " and " + MAX_TRIAL_DAYS);
        }
    }
}
