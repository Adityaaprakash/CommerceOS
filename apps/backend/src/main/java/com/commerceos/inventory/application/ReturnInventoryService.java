package com.commerceos.inventory.application;

import com.commerceos.inventory.application.InventoryDtos.StockMutationEntry;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.inventory.internal.persistence.InventoryItemJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.CommerceOsException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Applies immutable return movements using the canonical inventory lock and ledger engine. */
@Service
public class ReturnInventoryService implements ReturnInventoryPort {
    private final InventoryItemJdbcRepository inventoryItemRepository;
    private final InventoryMutationService inventoryMutationService;

    public ReturnInventoryService(
            InventoryItemJdbcRepository inventoryItemRepository, InventoryMutationService inventoryMutationService) {
        this.inventoryItemRepository =
                Objects.requireNonNull(inventoryItemRepository, "inventoryItemRepository must not be null");
        this.inventoryMutationService =
                Objects.requireNonNull(inventoryMutationService, "inventoryMutationService must not be null");
    }

    @Override
    public void applyReturnDisposition(ReturnDispositionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        if (command.restockQuantity() < 0
                || command.quarantineQuantity() < 0
                || command.restockQuantity() + command.quarantineQuantity() <= 0) {
            throw CommerceOsException.conflict("Return disposition requires a positive quantity.");
        }
        UUID inventoryId = inventoryItemRepository
                .findByVariantAndLocation(command.tenantId(), command.variantId(), command.stockLocationId())
                .map(item -> item.id())
                .orElseThrow(() ->
                        CommerceOsException.notFound("Return inventory item was not found at the receipt location."));
        inventoryMutationService.applyMutationsAtomically(
                command.tenantId(), ActorType.MERCHANT_USER, command.actorId(), buildEntries(command, inventoryId));
    }

    private static List<StockMutationEntry> buildEntries(ReturnDispositionCommand command, UUID inventoryId) {
        List<StockMutationEntry> entries = new ArrayList<>();
        if (command.restockQuantity() > 0) {
            entries.add(new StockMutationEntry(
                    inventoryId,
                    StockMovementType.RETURN_RESTOCK,
                    command.restockQuantity(),
                    0,
                    0,
                    0,
                    "RETURN_REQUEST",
                    command.returnRequestId(),
                    command.operationKey() + ":restock",
                    command.reason()));
        }
        if (command.quarantineQuantity() > 0) {
            entries.add(new StockMutationEntry(
                    inventoryId,
                    StockMovementType.RETURN_QUARANTINE,
                    0,
                    0,
                    0,
                    command.quarantineQuantity(),
                    "RETURN_REQUEST",
                    command.returnRequestId(),
                    command.operationKey() + ":quarantine",
                    command.reason()));
        }
        return entries;
    }
}
