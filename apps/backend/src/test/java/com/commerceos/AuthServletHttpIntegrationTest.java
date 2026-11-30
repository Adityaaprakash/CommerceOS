package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end embedded Tomcat HTTP verification proving {@code IdentityAuthFilter}, {@code CorsFilter},
 * {@code SecurityFilterChain}, spoofed host/proxy headers, duplicate cookies, and fail-closed routes
 * execute identically over a real servlet HTTP socket (not only {@code MockMvc}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AuthServletHttpIntegrationTest {

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        AbstractAuthIntegrationTest.registerProperties(registry);
    }

    @Test
    void liveServletHttpEnforcesOriginCsrfHeadersNoStoreAndFailClosedRoutes() throws Exception {
        HttpClient client = HttpClient.newBuilder().build();
        String baseUrl = "http://127.0.0.1:" + port;

        HttpRequest csrfReq = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/csrf"))
                .header("Origin", AbstractAuthIntegrationTest.MERCHANT_ORIGIN)
                .header("X-Forwarded-Host", "evil.attacker.test")
                .GET()
                .build();
        HttpResponse<String> csrfRes = client.send(csrfReq, HttpResponse.BodyHandlers.ofString());
        assertThat(csrfRes.statusCode()).isEqualTo(200);
        assertThat(csrfRes.headers().firstValue("Cache-Control")).hasValue("no-store, private");
        assertThat(csrfRes.body()).contains("\"audience\":\"MERCHANT\"").contains("\"csrfToken\"");

        HttpRequest untrustedLogout = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/logout"))
                .header("Origin", "https://evil.attacker.test")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> untrustedRes = client.send(untrustedLogout, HttpResponse.BodyHandlers.ofString());
        assertThat(untrustedRes.statusCode()).isEqualTo(403);
        assertThat(untrustedRes.body()).contains("\"code\":\"ORIGIN_REJECTED\"");

        HttpRequest duplicateCookieReq = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/session"))
                .header("Origin", AbstractAuthIntegrationTest.MERCHANT_ORIGIN)
                .header("Cookie", "__Host-cos_merchant=tok1; __Host-cos_merchant=tok2")
                .GET()
                .build();
        HttpResponse<String> dupRes = client.send(duplicateCookieReq, HttpResponse.BodyHandlers.ofString());
        assertThat(dupRes.statusCode()).isEqualTo(403);
        assertThat(dupRes.body()).contains("\"code\":\"AUDIENCE_MISMATCH\"");

        HttpRequest unimplemented = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/unimplemented"))
                .GET()
                .build();
        HttpResponse<String> unimplRes = client.send(unimplemented, HttpResponse.BodyHandlers.ofString());
        assertThat(unimplRes.statusCode()).isEqualTo(401);
    }
}
