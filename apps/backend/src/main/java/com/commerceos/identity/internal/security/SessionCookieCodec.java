package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * Manages strictly isolated audience session cookies ({@code __Host-cos_shopper},
 * {@code __Host-cos_merchant}, {@code __Host-cos_platform} in TLS mode) and pre-auth CSRF cookies.
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SessionCookieCodec {

    private final AuthProperties properties;

    public SessionCookieCodec(AuthProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    public String sessionCookieName(AuthAudience audience) {
        String base = switch (audience) {
            case SHOPPER -> "cos_shopper";
            case MERCHANT -> "cos_merchant";
            case PLATFORM -> "cos_platform";
        };
        return properties.cookie().secure() ? "__Host-" + base : base;
    }

    public String csrfCookieName(AuthAudience audience) {
        return sessionCookieName(audience) + "_csrf";
    }

    public void writeSessionCookie(
            HttpServletResponse response, AuthAudience audience, String rawSessionToken, Duration maxAge) {
        ResponseCookie cookie = ResponseCookie.from(sessionCookieName(audience), rawSessionToken)
                .httpOnly(true)
                .secure(properties.cookie().secure())
                .path("/")
                .sameSite(properties.cookie().sameSite())
                .maxAge(maxAge)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void clearSessionCookie(HttpServletResponse response, AuthAudience audience) {
        ResponseCookie cookie = ResponseCookie.from(sessionCookieName(audience), "")
                .httpOnly(true)
                .secure(properties.cookie().secure())
                .path("/")
                .sameSite(properties.cookie().sameSite())
                .maxAge(Duration.ZERO)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void writePreAuthCsrfCookie(HttpServletResponse response, AuthAudience audience, String bindingId) {
        ResponseCookie cookie = ResponseCookie.from(csrfCookieName(audience), bindingId)
                .httpOnly(true)
                .secure(properties.cookie().secure())
                .path("/")
                .sameSite(properties.cookie().sameSite())
                .maxAge(Duration.ofHours(2))
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void clearPreAuthCsrfCookie(HttpServletResponse response, AuthAudience audience) {
        ResponseCookie cookie = ResponseCookie.from(csrfCookieName(audience), "")
                .httpOnly(true)
                .secure(properties.cookie().secure())
                .path("/")
                .sameSite(properties.cookie().sameSite())
                .maxAge(Duration.ZERO)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public Optional<String> readSessionToken(HttpServletRequest request, AuthAudience targetAudience) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return Optional.empty();
        }
        rejectOtherAudienceCookies(cookies, targetAudience);
        return extractUniqueCookieValue(
                cookies,
                sessionCookieName(targetAudience),
                ApiErrorCode.AUDIENCE_MISMATCH,
                "Duplicate audience session cookie is rejected.");
    }

    public Optional<String> readPreAuthCsrfBinding(HttpServletRequest request, AuthAudience audience) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return Optional.empty();
        }
        return extractUniqueCookieValue(
                cookies,
                csrfCookieName(audience),
                ApiErrorCode.CSRF_INVALID,
                "Duplicate pre-auth CSRF cookie is rejected.");
    }

    private void rejectOtherAudienceCookies(Cookie[] cookies, AuthAudience targetAudience) {
        for (Cookie cookie : cookies) {
            if (cookie.getValue() == null || cookie.getValue().isBlank()) {
                continue;
            }
            for (AuthAudience candidateAudience : AuthAudience.values()) {
                if (candidateAudience != targetAudience
                        && cookie.getName().equals(sessionCookieName(candidateAudience))) {
                    throw CommerceOsException.of(
                            ApiErrorCode.AUDIENCE_MISMATCH, "Cross-audience session cookie is rejected.");
                }
            }
        }
    }

    private static Optional<String> extractUniqueCookieValue(
            Cookie[] cookies, String expectedName, ApiErrorCode duplicateCode, String duplicateMessage) {
        String found = null;
        for (Cookie cookie : cookies) {
            if (!expectedName.equals(cookie.getName())
                    || cookie.getValue() == null
                    || cookie.getValue().isBlank()) {
                continue;
            }
            if (found != null) {
                throw CommerceOsException.of(duplicateCode, duplicateMessage);
            }
            found = cookie.getValue();
        }
        return Optional.ofNullable(found);
    }
}
