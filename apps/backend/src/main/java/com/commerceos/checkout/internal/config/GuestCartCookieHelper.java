package com.commerceos.checkout.internal.config;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * Manages the opaque {@code HttpOnly} storefront guest cart cookie matching the host security
 * prefix conventions used by {@code SessionCookieCodec}.
 */
@Component
public class GuestCartCookieHelper {

    private final boolean secureCookie;
    private final String sameSite;

    public GuestCartCookieHelper(
            @Value("${commerceos.auth.cookie.secure:true}") boolean secureCookie,
            @Value("${commerceos.auth.cookie.same-site:Lax}") String sameSite) {
        this.secureCookie = secureCookie;
        this.sameSite = (sameSite == null || sameSite.isBlank()) ? "Lax" : sameSite;
    }

    public String cookieName() {
        return secureCookie ? "__Host-cos_guest_cart" : "cos_guest_cart";
    }

    public Optional<String> readRawGuestToken(HttpServletRequest request) {
        if (request == null) {
            return Optional.empty();
        }
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return Optional.empty();
        }
        String expected = cookieName();
        String found = null;
        for (Cookie cookie : cookies) {
            if (!expected.equals(cookie.getName())
                    || cookie.getValue() == null
                    || cookie.getValue().isBlank()) {
                continue;
            }
            if (found != null) {
                throw CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Guest cart token is invalid or expired.");
            }
            found = cookie.getValue();
        }
        return Optional.ofNullable(found);
    }

    public void writeGuestCookie(HttpServletResponse response, String rawGuestToken, Duration maxAge) {
        if (response == null) {
            return;
        }
        ResponseCookie cookie = ResponseCookie.from(cookieName(), rawGuestToken)
                .httpOnly(true)
                .secure(secureCookie)
                .path("/")
                .sameSite(sameSite)
                .maxAge(maxAge)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    public void clearGuestCookie(HttpServletResponse response) {
        if (response == null) {
            return;
        }
        ResponseCookie cookie = ResponseCookie.from(cookieName(), "")
                .httpOnly(true)
                .secure(secureCookie)
                .path("/")
                .sameSite(sameSite)
                .maxAge(Duration.ZERO)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
