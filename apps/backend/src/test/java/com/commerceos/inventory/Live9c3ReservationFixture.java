package com.commerceos.inventory;

import com.commerceos.CommerceOsApplication;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.shared.audit.ActorType;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** Explicitly invoked only by the disposable Phase 9C.3 browser verification. */
@EnabledIfEnvironmentVariable(named = "COMMERCEOS_9C3_DISPOSABLE_FIXTURE", matches = "true")
@SpringBootTest(
        classes = CommerceOsApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "spring.datasource.url=jdbc:postgresql://127.0.0.1:55469/commerceos",
            "spring.flyway.url=jdbc:postgresql://127.0.0.1:55469/commerceos"
        })
@ActiveProfiles("local")
class Live9c3ReservationFixture {
    @Autowired
    private InventoryReservationPort reservations;

    @Test
    void reserveThroughDomainWorkflow() {
        UUID tenant = UUID.fromString(System.getenv("COMMERCEOS_9C3_TENANT"));
        UUID variant = UUID.fromString(System.getenv("COMMERCEOS_9C3_VARIANT"));
        UUID location = UUID.fromString(System.getenv("COMMERCEOS_9C3_LOCATION"));
        reservations.reserve(new ReserveStockCommand(
                tenant,
                "live-9c3-fixture-" + UUID.randomUUID(),
                null,
                location,
                null,
                ActorType.SYSTEM,
                "phase-9c3-fixture",
                "Disposable verification reservation",
                List.of(new ReservationLineInput(variant, location, 2, null, null)),
                List.of()));
    }
}
