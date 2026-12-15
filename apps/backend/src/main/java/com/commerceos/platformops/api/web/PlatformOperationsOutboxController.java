package com.commerceos.platformops.api.web;

import com.commerceos.platformops.application.PlatformOutboxReplayDtos.PlatformOutboxDetailResponse;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.PlatformOutboxListResponse;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.ReplayOutboxRequest;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.ReplayOutboxResponse;
import com.commerceos.platformops.application.PlatformOutboxReplayService;
import com.commerceos.shared.security.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform operations endpoints for inspecting dead-lettered outbox operations and triggering
 * step-up MFA protected asynchronous replay ({@code POST /api/v1/platform/operations/outbox/{id}/replay}).
 */
@RestController
@RequestMapping("/api/v1/platform/operations")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Platform Operations",
        description = "Platform dead-letter outbox queue inspection and authorized replay operations")
public class PlatformOperationsOutboxController {

    private final PlatformOutboxReplayService replayService;

    public PlatformOperationsOutboxController(PlatformOutboxReplayService replayService) {
        this.replayService = Objects.requireNonNull(replayService, "replayService must not be null");
    }

    @GetMapping("/outbox")
    @Operation(summary = "List platform-visible outbox operations without PII payloads")
    public ResponseEntity<PlatformOutboxListResponse> listOutboxOperations(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestParam(value = "state", required = false) String state,
            @RequestParam(value = "tenantId", required = false) UUID tenantId,
            @RequestParam(value = "limit", required = false) Integer limit) {
        PlatformOutboxListResponse body = replayService.listOutboxOperations(actor, state, tenantId, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping("/outbox/{id}")
    @Operation(summary = "Inspect sanitized outbox failure state and immutable replay history")
    public ResponseEntity<PlatformOutboxDetailResponse> inspectOutboxOperation(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID id) {
        PlatformOutboxDetailResponse body = replayService.inspectOutboxOperation(actor, id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PostMapping("/outbox/{id}/replay")
    @Operation(summary = "Schedule authorized asynchronous replay of an eligible dead-letter outbox event")
    public ResponseEntity<ReplayOutboxResponse> replayOutboxEvent(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID id,
            @Valid @RequestBody ReplayOutboxRequest request) {
        ReplayOutboxResponse response = replayService.scheduleReplay(actor, id, request);
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(response);
    }
}
