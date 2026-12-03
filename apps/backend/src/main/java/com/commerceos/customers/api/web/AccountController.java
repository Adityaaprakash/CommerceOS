package com.commerceos.customers.api.web;

import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.customers.application.CustomerDtos.CustomerAddressListResponse;
import com.commerceos.customers.application.CustomerDtos.CustomerAddressResponse;
import com.commerceos.customers.application.CustomerDtos.CustomerProfileResponse;
import com.commerceos.customers.application.CustomerDtos.PersonalDataExportResponse;
import com.commerceos.customers.application.CustomerDtos.PrivacyRequestPageResponse;
import com.commerceos.customers.application.CustomerDtos.PrivacyRequestResponse;
import com.commerceos.customers.application.CustomerDtos.SubmitPrivacyRequest;
import com.commerceos.customers.application.CustomerDtos.UpdateCustomerAddressRequest;
import com.commerceos.customers.application.CustomerDtos.UpdateCustomerProfileRequest;
import com.commerceos.customers.application.CustomerProfileService;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Storefront shopper account REST endpoints for tenant-scoped customer profiles, India delivery
 * addresses, DPDP privacy request submission/history, and personal data exports.
 */
@RestController
@RequestMapping("/api/v1/account")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Shopper Account",
        description = "Authenticated shopper customer profile, delivery addresses, and DPDP privacy workflows")
public class AccountController {

    private final CustomerProfileService profileService;
    private final CustomerAddressService addressService;
    private final PrivacyRequestService privacyRequestService;

    public AccountController(
            CustomerProfileService profileService,
            CustomerAddressService addressService,
            PrivacyRequestService privacyRequestService) {
        this.profileService = Objects.requireNonNull(profileService, "profileService must not be null");
        this.addressService = Objects.requireNonNull(addressService, "addressService must not be null");
        this.privacyRequestService =
                Objects.requireNonNull(privacyRequestService, "privacyRequestService must not be null");
    }

    @GetMapping("/profile")
    @Operation(summary = "Get the authenticated shopper's tenant-scoped customer profile")
    public ResponseEntity<CustomerProfileResponse> getProfile(@AuthenticationPrincipal AuthenticatedActor actor) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CustomerProfileResponse response = profileService.getProfile(actor, tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PatchMapping("/profile")
    @Operation(summary = "Update the authenticated shopper's customer profile (requires If-Match ETag version)")
    public ResponseEntity<CustomerProfileResponse> updateProfile(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateCustomerProfileRequest request) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        CustomerProfileResponse response = profileService.updateProfile(actor, tenantId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @GetMapping("/addresses")
    @Operation(summary = "List saved delivery addresses for the authenticated shopper")
    public ResponseEntity<CustomerAddressListResponse> listAddresses(
            @AuthenticationPrincipal AuthenticatedActor actor) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CustomerAddressListResponse response = addressService.listAddresses(actor, tenantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/addresses")
    @Operation(summary = "Create a delivery address for the authenticated shopper")
    public ResponseEntity<CustomerAddressResponse> createAddress(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody CreateCustomerAddressRequest request) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CustomerAddressResponse response = addressService.createAddress(actor, tenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/account/addresses/" + response.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @GetMapping("/addresses/{addressId}")
    @Operation(summary = "Get a single saved delivery address owned by the authenticated shopper")
    public ResponseEntity<CustomerAddressResponse> getAddress(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID addressId) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CustomerAddressResponse response = addressService.getAddress(actor, tenantId, addressId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PatchMapping("/addresses/{addressId}")
    @Operation(summary = "Update an owned saved delivery address (requires If-Match ETag version)")
    public ResponseEntity<CustomerAddressResponse> updateAddress(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID addressId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateCustomerAddressRequest request) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        CustomerAddressResponse response =
                addressService.updateAddress(actor, tenantId, addressId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @DeleteMapping("/addresses/{addressId}")
    @Operation(summary = "Delete an owned saved delivery address (promotes earliest remaining address if default)")
    public ResponseEntity<Void> deleteAddress(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID addressId) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        addressService.deleteAddress(actor, tenantId, addressId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/privacy-requests")
    @Operation(summary = "List DPDP privacy requests submitted by the authenticated shopper")
    public ResponseEntity<PrivacyRequestPageResponse> listPrivacyRequests(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        PrivacyRequestPageResponse response = privacyRequestService.listForShopper(actor, tenantId, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/privacy-requests")
    @Operation(summary = "Submit an idempotent DPDP privacy request from the authenticated shopper account")
    public ResponseEntity<PrivacyRequestResponse> submitPrivacyRequest(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody SubmitPrivacyRequest request,
            HttpServletRequest httpRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        PrivacyRequestResponse response = privacyRequestService.submitForShopper(actor, tenantId, request, httpRequest);
        HttpStatus status = response.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED;
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .header("Idempotent-Replay", Boolean.toString(response.idempotentReplay()))
                .eTag(Long.toString(response.version()));
        if (!response.idempotentReplay()) {
            builder.location(URI.create("/api/v1/account/privacy-requests/" + response.id()));
        }
        return builder.body(response);
    }

    @GetMapping("/privacy-requests/{requestId}")
    @Operation(summary = "Get status of an owned DPDP privacy request")
    public ResponseEntity<PrivacyRequestResponse> getPrivacyRequest(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID requestId) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        PrivacyRequestResponse response = privacyRequestService.getForShopper(actor, tenantId, requestId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @GetMapping("/privacy-requests/{requestId}/export")
    @Operation(summary = "Download JSON personal data export foundation for an ACCESS/EXPORT privacy request")
    public ResponseEntity<PersonalDataExportResponse> exportPersonalData(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID requestId) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        PersonalDataExportResponse response = privacyRequestService.exportForShopper(actor, tenantId, requestId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
