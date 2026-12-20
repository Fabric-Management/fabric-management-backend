package com.fabricmanagement.inventory.location.app.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.inventory.location.app.WarehouseLocationService;
import com.fabricmanagement.inventory.location.domain.WarehouseLocationType;
import com.fabricmanagement.inventory.location.dto.WarehouseLocationDto;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ProductionLocationAdapterTest {

  @Mock private WarehouseLocationService warehouseLocationService;
  @InjectMocks private ProductionLocationAdapter adapter;

  @Test
  void validatesActiveOperationalStorageQualityAreaAsQcTarget() {
    UUID locationId = UUID.randomUUID();
    when(warehouseLocationService.getById(locationId))
        .thenReturn(location(locationId, true, true, true, true));

    var result = adapter.validateQcLocation(locationId);

    assertThat(result.locationId()).isEqualTo(locationId);
    assertThat(result.locationCode()).isEqualTo("QC-HOLD");
    assertThat(result.validQcLocation()).isTrue();
  }

  @Test
  void rejectsQualityAreaThatIsNotStorageCapable() {
    UUID locationId = UUID.randomUUID();
    when(warehouseLocationService.getById(locationId))
        .thenReturn(location(locationId, true, true, false, true));

    assertThat(adapter.validateQcLocation(locationId).validQcLocation()).isFalse();
  }

  @Test
  void rejectsStorageLocationWithoutQualityDesignation() {
    UUID locationId = UUID.randomUUID();
    when(warehouseLocationService.getById(locationId))
        .thenReturn(location(locationId, true, true, true, false));

    assertThat(adapter.validateQcLocation(locationId).validQcLocation()).isFalse();
  }

  @Test
  void rejectsInactiveOrNonOperationalQualityAreas() {
    UUID inactiveId = UUID.randomUUID();
    UUID blockedId = UUID.randomUUID();
    when(warehouseLocationService.getById(inactiveId))
        .thenReturn(location(inactiveId, false, false, true, true));
    when(warehouseLocationService.getById(blockedId))
        .thenReturn(location(blockedId, true, false, true, true));

    assertThat(adapter.validateQcLocation(inactiveId).validQcLocation()).isFalse();
    assertThat(adapter.validateQcLocation(blockedId).validQcLocation()).isFalse();
  }

  @Test
  void mapsTenantScopedTargetsAndLocationRefsWithoutLeakingIwmDtos() {
    UUID tenantId = UUID.randomUUID();
    UUID locationId = UUID.randomUUID();
    WarehouseLocationDto location =
        WarehouseLocationDto.builder()
            .id(locationId)
            .code("QC-HOLD")
            .name("QC Hold")
            .path("MAIN/QC-HOLD")
            .build();
    when(warehouseLocationService.findQcRelocationTargets(tenantId)).thenReturn(List.of(location));
    when(warehouseLocationService.findByIds(tenantId, List.of(locationId)))
        .thenReturn(List.of(location));

    assertThat(adapter.findQualityRelocationTargets(tenantId))
        .singleElement()
        .satisfies(
            target -> {
              assertThat(target.id()).isEqualTo(locationId);
              assertThat(target.code()).isEqualTo("QC-HOLD");
              assertThat(target.name()).isEqualTo("QC Hold");
              assertThat(target.path()).isEqualTo("MAIN/QC-HOLD");
            });
    assertThat(adapter.findLocationRefs(tenantId, List.of(locationId)))
        .singleElement()
        .satisfies(
            ref -> {
              assertThat(ref.id()).isEqualTo(locationId);
              assertThat(ref.code()).isEqualTo("QC-HOLD");
              assertThat(ref.name()).isEqualTo("QC Hold");
            });
    verify(warehouseLocationService).findQcRelocationTargets(tenantId);
    verify(warehouseLocationService).findByIds(tenantId, List.of(locationId));
  }

  /** STOCK-BALANCE-1, TD-122 and TD-127: where stock may be moved to. */
  @Test
  void acceptsAnActiveOperationalLocationOfTheTenantAsTransferTarget() {
    UUID tenantId = UUID.randomUUID();
    UUID locationId = UUID.randomUUID();
    when(warehouseLocationService.findByIds(tenantId, List.of(locationId)))
        .thenReturn(List.of(location(locationId, true, true, true, false)));

    var result = adapter.validateTransferTarget(tenantId, locationId);

    assertThat(result.locationId()).isEqualTo(locationId);
    assertThat(result.locationCode()).isEqualTo("QC-HOLD");
    assertThat(result.validTransferTarget()).isTrue();
  }

  @Test
  void rejectsAnInactiveBlockedOrUnknownLocationAsTransferTargetWithoutThrowing() {
    UUID tenantId = UUID.randomUUID();
    UUID inactiveId = UUID.randomUUID();
    UUID blockedId = UUID.randomUUID();
    UUID unknownId = UUID.randomUUID();
    when(warehouseLocationService.findByIds(tenantId, List.of(inactiveId)))
        .thenReturn(List.of(location(inactiveId, false, true, true, false)));
    when(warehouseLocationService.findByIds(tenantId, List.of(blockedId)))
        .thenReturn(List.of(location(blockedId, true, false, true, false)));
    when(warehouseLocationService.findByIds(tenantId, List.of(unknownId))).thenReturn(List.of());

    assertThat(adapter.validateTransferTarget(tenantId, inactiveId).validTransferTarget())
        .isFalse();
    assertThat(adapter.validateTransferTarget(tenantId, blockedId).validTransferTarget()).isFalse();
    // Another tenant's location is not found by the tenant-scoped read: the same answer.
    var unknown = adapter.validateTransferTarget(tenantId, unknownId);
    assertThat(unknown.validTransferTarget()).isFalse();
    assertThat(unknown.locationCode()).isNull();
    assertThat(adapter.validateTransferTarget(tenantId, null).validTransferTarget()).isFalse();
  }

  private WarehouseLocationDto location(
      UUID id, boolean active, boolean operational, boolean storage, boolean qualityArea) {
    return WarehouseLocationDto.builder()
        .id(id)
        .code("QC-HOLD")
        .type(WarehouseLocationType.WAREHOUSE)
        .isActive(active)
        .operational(operational)
        .storageLocation(storage)
        .qualityArea(qualityArea)
        .build();
  }
}
