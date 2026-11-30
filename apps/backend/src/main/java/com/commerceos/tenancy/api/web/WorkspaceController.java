package com.commerceos.tenancy.api.web;

import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.StaffDtos.WorkspaceListResponse;
import com.commerceos.tenancy.application.WorkspaceDiscoveryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Discovers active authorized merchant workspaces without binding a single tenant header.
 */
@RestController
@RequestMapping("/api/v1/auth")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Authentication", description = "Identity, session, and workspace discovery endpoints")
public class WorkspaceController {

    private final WorkspaceDiscoveryService workspaceDiscoveryService;

    public WorkspaceController(WorkspaceDiscoveryService workspaceDiscoveryService) {
        this.workspaceDiscoveryService =
                Objects.requireNonNull(workspaceDiscoveryService, "workspaceDiscoveryService must not be null");
    }

    @GetMapping("/workspaces")
    @Operation(summary = "List authorized merchant workspaces for the authenticated merchant session")
    public ResponseEntity<WorkspaceListResponse> listAuthorizedWorkspaces(
            @AuthenticationPrincipal AuthenticatedActor actor) {
        WorkspaceListResponse body =
                new WorkspaceListResponse(workspaceDiscoveryService.listAuthorizedWorkspaces(actor));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
