package com.commerceos.checkout.internal.config;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * Manages the bounded multi-order opaque {@code HttpOnly} storefront guest order access cookie
 * ({@code __Host-cos_guest_order} / {@code cos_guest_order}), preserving access across multiple
 * orders placed within one anonymous browser session without storing any plaintext DB secret.
 */
@Component
public class GuestOrderCookieHelper {

    public static final int MAX_RETAINED_ORDER_TOKENS = 8;
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");

    private final boolean secureCookie;
    private final String sameSite;

    public GuestOrderCookieHelper(
            @Value("${commerceos.auth.cookie.secure:true}") boolean secureCookie,
            @Value("${commerceos.auth.cookie.same-site:Lax}") String sameSite) {
        this.secureCookie = secureCookie;
        this.sameSite = (sameSite == null || sameSite.isBlank()) ? "Lax" : sameSite;
    }

    public String cookieName() {
        return secureCookie ? "__Host-cos_guest_order" : "cos_guest_order";
    }

    public List<String> readTokens(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) {
            return List.of();
        }
        String expected = cookieName();
        List<String> valid = new ArrayList<>();
        for (Cookie cookie : request.getCookies()) {
            if (!expected.equals(cookie.getName()) || cookie.getValue() == null) {
                continue;
            }
            for (String part : cookie.getValue().split("\\.")) {
                if (HEX64.matcher(part).matches() && !valid.contains(part)) {
                    valid.add(part);
                    if (valid.size() >= MAX_RETAINED_ORDER_TOKENS) {
                        return List.copyOf(valid);
                    }
                }
            }
        }
        return List.copyOf(valid);
    }

    public void appendTokenAndWriteCookie(
            HttpServletRequest request, HttpServletResponse response, String freshToken, Duration maxAge) {
        if (response == null || freshToken == null || !HEX64.matcher(freshToken).matches()) {
            return;
        }
        List<String> merged = new ArrayList<>();
        merged.add(freshToken);
        for (String existing : readTokens(request)) {
            if (!freshToken.equals(existing) && merged.size() < MAX_RETAINED_ORDER_TOKENS) {
                merged.add(existing);
            }
        }
        ResponseCookie cookie = ResponseCookie.from(cookieName(), String.join(".", merged))
                .httpOnly(true)
                .secure(secureCookie)
                .path("/")
                .sameSite(sameSite)
                .maxAge(maxAge)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
