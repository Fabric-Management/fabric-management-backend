package com.fabricmanagement.production.core.stockunit.app.listener;

import com.fabricmanagement.production.core.inventory.api.facade.InventoryFacade;
import com.fabricmanagement.production.core.inventory.domain.enums.InventoryTransactionReasonCode;
import com.fabricmanagement.production.core.inventory.domain.enums.InventoryTransactionType;
import com.fabricmanagement.production.core.stockunit.domain.event.StockUnitTransferredEvent;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
@Slf4j
public class StockUnitInventoryBridgeListener {

  private final InventoryFacade inventoryFacade;

  /**
   * StockUnit location transfer → InventoryTransaction TRANSFER_OUT + TRANSFER_IN
   *
   * <p>Both legs record the same quantity in the lot's own unit (TD-122): 125 m for a roll of a lot
   * counted in metres, never its 30 kg. They are written in the transfer's own transaction, so a
   * failure of either leg undoes the arrival as well.
   *
   * <p>Note: This does NOT duplicate BatchTransferredEvent handling. Batch transfer = entire lot
   * moves. StockUnit transfer = single physical unit moves.
   */
  @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
  public void onStockUnitTransferred(StockUnitTransferredEvent event) {
    UUID batchId = event.getBatchId();
    BigDecimal quantity = event.getQuantity();
    String unitStr = event.getQuantityUnit();

    log.debug(
        "Bridging StockUnitTransferredEvent to InventoryTransaction for StockUnit {}",
        event.getBarcode());

    inventoryFacade.logTransaction(
        event.getTenantId(),
        batchId,
        InventoryTransactionType.TRANSFER_OUT,
        quantity,
        unitStr,
        event.getFromLocationId(),
        event.getStockUnitId(),
        "STOCK_UNIT",
        "StockUnit transfer out: " + event.getBarcode(),
        InventoryTransactionReasonCode.NORMAL_OPERATION,
        event.getEventId().toString() + "_SU_OUT");

    inventoryFacade.logTransaction(
        event.getTenantId(),
        batchId,
        InventoryTransactionType.TRANSFER_IN,
        quantity,
        unitStr,
        event.getToLocationId(),
        event.getStockUnitId(),
        "STOCK_UNIT",
        "StockUnit transfer in: " + event.getBarcode(),
        InventoryTransactionReasonCode.NORMAL_OPERATION,
        event.getEventId().toString() + "_SU_IN");
  }
}
