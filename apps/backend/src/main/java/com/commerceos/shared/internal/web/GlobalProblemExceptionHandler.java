package com.commerceos.shared.internal.web;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Standardized RFC 9457 (application/problem+json) exception handler.
 * Strictly suppresses stack traces, SQL errors, credentials, and internal exception details.
 */
@RestControllerAdvice
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class GlobalProblemExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalProblemExceptionHandler.class);
    private static final Pattern SAFE_CORRELATION_ID = Pattern.compile("^[A-Za-z0-9._-]{8,64}$");

    @ExceptionHandler(CommerceOsException.class)
    ResponseEntity<ProblemDetail> handleCommerceOsException(CommerceOsException ex, HttpServletRequest request) {
        ResponseEntity<ProblemDetail> response = buildResponse(
                ex.errorCode(), SafeMetadataSanitizer.sanitizeSummary(ex.safeDetail(), 500), ex.violations(), request);
        if (ex.retryAfterSeconds() != null) {
            return ResponseEntity.status(ex.errorCode().status())
                    .header("Retry-After", String.valueOf(ex.retryAfterSeconds()))
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(response.getBody());
        }
        return response;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ProblemDetail> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpServletRequest request) {
        List<FieldViolation> violations = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> new FieldViolation(
                        "/" + fe.getField().replace('.', '/'),
                        SafeMetadataSanitizer.sanitizeSummary(
                                fe.getDefaultMessage() == null ? "Invalid value" : fe.getDefaultMessage(), 200),
                        "FIELD_INVALID"))
                .toList();
        return buildResponse(ApiErrorCode.VALIDATION_FAILED, "Request validation failed.", violations, request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ProblemDetail> handleConstraintViolation(
            ConstraintViolationException ex, HttpServletRequest request) {
        List<FieldViolation> violations = ex.getConstraintViolations().stream()
                .map(cv -> new FieldViolation(
                        "/" + cv.getPropertyPath().toString().replace('.', '/'),
                        SafeMetadataSanitizer.sanitizeSummary(cv.getMessage(), 200),
                        "CONSTRAINT_VIOLATION"))
                .toList();
        return buildResponse(ApiErrorCode.VALIDATION_FAILED, "Constraint validation failed.", violations, request);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProblemDetail> handleUnreadableBody(HttpMessageNotReadableException ex, HttpServletRequest request) {
        return buildResponse(
                ApiErrorCode.MALFORMED_REQUEST, "Request payload is malformed or unreadable.", List.of(), request);
    }

    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ProblemDetail> handleAuthentication(AuthenticationException ex, HttpServletRequest request) {
        return buildResponse(
                ApiErrorCode.AUTHENTICATION_REQUIRED,
                "Authentication is required to access this resource.",
                List.of(),
                request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ProblemDetail> handleAccessDenied(AccessDeniedException ex, HttpServletRequest request) {
        return buildResponse(
                ApiErrorCode.FORBIDDEN, "You do not have permission to access this resource.", List.of(), request);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ProblemDetail> handleNotFound(NoResourceFoundException ex, HttpServletRequest request) {
        return buildResponse(ApiErrorCode.NOT_FOUND, "The requested resource was not found.", List.of(), request);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ProblemDetail> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex, HttpServletRequest request) {
        return buildResponse(
                ApiErrorCode.METHOD_NOT_ALLOWED, "HTTP method is not supported for this endpoint.", List.of(), request);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<ProblemDetail> handleMissingHeader(MissingRequestHeaderException ex, HttpServletRequest request) {
        if ("X-Tenant-Id".equalsIgnoreCase(ex.getHeaderName())) {
            return buildResponse(
                    ApiErrorCode.TENANT_SELECTION_REQUIRED,
                    "Required X-Tenant-Id header is missing.",
                    List.of(),
                    request);
        }
        if ("If-Match".equalsIgnoreCase(ex.getHeaderName())) {
            return buildResponse(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Required If-Match version header is missing.",
                    List.of(),
                    request);
        }
        return buildResponse(ApiErrorCode.BAD_REQUEST, "A required request header is missing.", List.of(), request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ProblemDetail> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex, HttpServletRequest request) {
        String name = SafeMetadataSanitizer.sanitizeSummary(ex.getName() == null ? "parameter" : ex.getName(), 64);
        return buildResponse(
                ApiErrorCode.BAD_REQUEST, "Invalid value for request parameter '" + name + "'.", List.of(), request);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<ProblemDetail> handleMissingParameter(
            MissingServletRequestParameterException ex, HttpServletRequest request) {
        String name = SafeMetadataSanitizer.sanitizeSummary(
                ex.getParameterName() == null ? "parameter" : ex.getParameterName(), 64);
        return buildResponse(
                ApiErrorCode.BAD_REQUEST, "Required request parameter '" + name + "' is missing.", List.of(), request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, HttpServletRequest request) {
        String traceId = resolveTraceId(request);
        log.error("Unhandled request failure [traceId={}, path={}]", traceId, request.getRequestURI(), ex);
        return buildResponse(ApiErrorCode.INTERNAL_ERROR, "An unexpected error occurred.", List.of(), request, traceId);
    }

    private ResponseEntity<ProblemDetail> buildResponse(
            ApiErrorCode errorCode, String detail, List<FieldViolation> violations, HttpServletRequest request) {
        return buildResponse(errorCode, detail, violations, request, resolveTraceId(request));
    }

    private ResponseEntity<ProblemDetail> buildResponse(
            ApiErrorCode errorCode,
            String detail,
            List<FieldViolation> violations,
            HttpServletRequest request,
            String traceId) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(errorCode.status(), detail);
        problem.setType(errorCode.typeUri());
        problem.setTitle(errorCode.defaultTitle());
        problem.setInstance(URI.create(request.getRequestURI()));
        problem.setProperty("code", errorCode.name());
        problem.setProperty("traceId", traceId);
        problem.setProperty("violations", violations == null ? List.of() : violations);
        return ResponseEntity.status(errorCode.status())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private String resolveTraceId(HttpServletRequest request) {
        String mdcTraceId = MDC.get("traceId");
        if (mdcTraceId != null && SAFE_CORRELATION_ID.matcher(mdcTraceId).matches()) {
            return mdcTraceId;
        }
        String correlationHeader = request.getHeader("X-Correlation-Id");
        if (correlationHeader == null) {
            correlationHeader = request.getHeader("X-Request-Id");
        }
        if (correlationHeader != null
                && SAFE_CORRELATION_ID.matcher(correlationHeader).matches()) {
            return correlationHeader;
        }
        return UUID.randomUUID().toString();
    }
}
