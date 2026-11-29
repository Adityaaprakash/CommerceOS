package com.commerceos.shared.internal.config;

import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Enforces fail-closed execution mode separation between {@code api} and {@code worker} runtime
 * profiles before database pools, Flyway migrations, or web listeners initialize.
 */
@Component
public class ExecutionProfileGuard implements BeanFactoryPostProcessor, EnvironmentAware, Ordered {

    private Environment environment;

    public ExecutionProfileGuard() {}

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        validate(this.environment);
    }

    public static void validate(Environment environment) {
        Objects.requireNonNull(environment, "environment must not be null");
        Set<String> activeProfiles = Arrays.stream(environment.getActiveProfiles())
                .map(String::trim)
                .filter(p -> !p.isEmpty())
                .collect(Collectors.toSet());

        validateProfileCombinations(activeProfiles);
        validateModeProperties(activeProfiles, environment);
    }

    private static void validateProfileCombinations(Set<String> activeProfiles) {
        if (activeProfiles.contains("api") && activeProfiles.contains("worker")) {
            throw new IllegalStateException(
                    "Ambiguous execution profile: 'api' and 'worker' profiles cannot both be active");
        }
        if (activeProfiles.contains("prod") && (activeProfiles.contains("local") || activeProfiles.contains("test"))) {
            throw new IllegalStateException("Unsafe execution profile: 'local' or 'test' cannot be active with 'prod'");
        }
        boolean hasExecutionProfile = activeProfiles.stream()
                .anyMatch(profile -> "api".equals(profile)
                        || "worker".equals(profile)
                        || "local".equals(profile)
                        || "test".equals(profile));
        if (!hasExecutionProfile) {
            throw new IllegalStateException(
                    "Ambiguous execution profile: specify 'api' or 'worker' (or 'local'/'test' in non-production)");
        }
    }

    private static void validateModeProperties(Set<String> activeProfiles, Environment environment) {
        String configuredMode = environment.getProperty("commerceos.execution.mode", "");
        boolean schedulingEnabled =
                Boolean.parseBoolean(environment.getProperty("commerceos.worker.scheduling-enabled", "false"));

        if (activeProfiles.contains("worker")) {
            String webType = environment.getProperty("spring.main.web-application-type", "servlet");
            if (!"worker".equals(configuredMode) || !schedulingEnabled || !"none".equalsIgnoreCase(webType)) {
                throw new IllegalStateException(
                        "Worker profile misconfigured: worker execution must disable web endpoints and enable worker scheduling cleanly");
            }
            return;
        }
        if (!"api".equals(configuredMode) || schedulingEnabled) {
            throw new IllegalStateException(
                    "API/non-worker profile misconfigured: background worker scheduling must remain disabled outside 'worker' profile");
        }
    }
}
