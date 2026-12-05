package com.commerceos.checkout.api.web;

import com.commerceos.checkout.application.ServiceabilityService;
import com.commerceos.checkout.application.ServiceabilityService.ServiceabilityResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StorefrontServiceabilityController {
    private final ServiceabilityService service;

    public StorefrontServiceabilityController(ServiceabilityService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/storefront/serviceability")
    public ResponseEntity<ServiceabilityResponse> check(
            @RequestParam("postalCode") String postalCode, HttpServletRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(service.check(postalCode, request));
    }
}
