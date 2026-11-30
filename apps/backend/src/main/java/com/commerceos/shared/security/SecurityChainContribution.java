package com.commerceos.shared.security;

import org.springframework.security.config.annotation.web.builders.HttpSecurity;

/**
 * Allows domain modules (such as identity) to configure route security and filters cleanly
 * without introducing circular dependencies onto {@code com.commerceos.shared.internal}.
 */
@FunctionalInterface
public interface SecurityChainContribution {

    void customize(HttpSecurity http) throws Exception;
}
