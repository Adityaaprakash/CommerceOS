package com.commerceos;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.internal.web.GlobalProblemExceptionHandler;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

class ProblemDetailWebTests {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new GlobalProblemExceptionHandler())
                .build();
    }

    @Test
    void validationFailureRendersRfc9457JsonPointersWithoutEchoingSecrets() throws Exception {
        String payload = """
                {"email":"","secretToken":"super-secret-value-123"}
                """;

        mockMvc.perform(post("/test/validate")
                        .header("X-Correlation-Id", "corr-12345678")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnprocessableContent())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.traceId").value("corr-12345678"))
                .andExpect(jsonPath("$.type")
                        .value(ApiErrorCode.VALIDATION_FAILED.typeUri().toString()))
                .andExpect(jsonPath("$.violations[0].pointer").exists())
                .andExpect(content().string(not(containsString("super-secret-value-123"))));
    }

    @Test
    void malformedJsonRenders400ProblemDetailWithoutJacksonInternals() throws Exception {
        mockMvc.perform(post("/test/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": [unclosed"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"))
                .andExpect(jsonPath("$.traceId").isNotEmpty())
                .andExpect(content().string(not(containsString("jackson"))))
                .andExpect(content().string(not(containsString("JsonParseException"))));
    }

    @Test
    void uncaughtExceptionRedactsSqlCredentialsAndExceptionClassNames() throws Exception {
        mockMvc.perform(get("/test/boom").header("X-Correlation-Id", "bad\nheader\rvalue"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."))
                .andExpect(jsonPath("$.traceId").isNotEmpty())
                .andExpect(jsonPath("$.traceId").value(not(containsString("header"))))
                .andExpect(jsonPath("$.traceId")
                        .value(matchesPattern("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")))
                .andExpect(content().string(not(containsString("jdbc:postgresql"))))
                .andExpect(content().string(not(containsString("secret_pw"))))
                .andExpect(content().string(not(containsString("IllegalStateException"))))
                .andExpect(content().string(not(containsString("SELECT * FROM users"))));
    }

    @Test
    void domainConflictExceptionAndMethodNotAllowedRenderStandardProblemJson() throws Exception {
        mockMvc.perform(get("/test/domain-conflict"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.violations[0].pointer").value("/slug"))
                .andExpect(jsonPath("$.violations[0].code").value("ALREADY_EXISTS"));

        mockMvc.perform(get("/test/validate"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    @RestController
    static class ProbeController {

        @PostMapping("/test/validate")
        String validate(@Valid @RequestBody ProbeRequest request) {
            return "ok";
        }

        @GetMapping("/test/boom")
        String boom() {
            throw new IllegalStateException(
                    "DB failure on jdbc:postgresql://db:5432/prod password=secret_pw SELECT * FROM users");
        }

        @GetMapping("/test/domain-conflict")
        String conflict() {
            throw new CommerceOsException(
                    ApiErrorCode.CONFLICT,
                    "Resource conflict detected.",
                    List.of(new FieldViolation("/slug", "Already registered", "ALREADY_EXISTS")),
                    null);
        }
    }

    record ProbeRequest(
            @NotBlank(message = "must not be blank") String email,

            @Size(min = 32, message = "must be at least 32 characters")
            String secretToken) {}
}
