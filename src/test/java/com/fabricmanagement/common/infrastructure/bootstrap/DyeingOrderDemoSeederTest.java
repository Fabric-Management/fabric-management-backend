package com.fabricmanagement.common.infrastructure.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.bootstrap.DyeingOrderDemoSeeder.Outcome;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.platform.user.app.UserQueryService;
import com.fabricmanagement.platform.user.domain.User;
import com.fabricmanagement.platform.user.infra.repository.UserRepository;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.batch.dto.BatchDto;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderUnitReservationService;
import com.fabricmanagement.production.core.workorder.domain.FulfillmentType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderModuleType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.CreateWorkOrderRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderFilterRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoiceDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoicesDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.StockCapabilityDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderResponse;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The playground's seeded hard hold (QC-STOP-2 §6 scenario 4, A12): what the step writes, as whom,
 * and every case in which it writes nothing. The database side is {@code SalesQuoteDemoSeedIT}.
 */
@ExtendWith(MockitoExtension.class)
class DyeingOrderDemoSeederTest {

  private static final UUID TENANT_ID = UUID.randomUUID();
  private static final UUID SEED_ACTOR_ID = UUID.randomUUID();
  private static final UUID DYLAN_ID = UUID.randomUUID();
  private static final UUID LOT_ID = UUID.randomUUID();
  private static final UUID PRODUCT_ID = UUID.randomUUID();
  private static final UUID ORDER_ID = UUID.randomUUID();

  @Mock private WorkOrderService workOrders;
  @Mock private WorkOrderUnitReservationService reservations;
  @Mock private WorkOrderMaterialQueryService materials;
  @Mock private BatchService batches;
  @Mock private UserRepository users;
  @Mock private UserQueryService userQueries;

  @Captor private ArgumentCaptor<List<UUID>> reservedUnitIds;

  /** The lot's eighteen rolls by barcode, in barcode order. */
  private final Map<String, UUID> rollIds = new LinkedHashMap<>();

  private DyeingOrderDemoSeeder seeder;

  @BeforeEach
  void setUp() {
    seeder =
        new DyeingOrderDemoSeeder(workOrders, reservations, materials, batches, users, userQueries);
    for (int index = 1; index <= 18; index++) {
      rollIds.put(String.format("PM-24020-%02d", index), UUID.randomUUID());
    }
    TenantContext.setCurrentTenantId(TENANT_ID);
    TenantContext.setCurrentUserId(SEED_ACTOR_ID);
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void seedFor_sendsADyeingOrderAndReservesTheEightNamedRollsAsDylanHue() {
    noDemoOrderYet();
    lotExists();
    dylanExists();
    dylanHolds(true, true);
    freeRolls(allRolls());
    orderIsCreated();
    AtomicReference<UUID> actorDuringReservation = new AtomicReference<>();
    when(reservations.reserve(
            eq(ORDER_ID), eq(LOT_ID), anyList(), eq(DyeingOrderDemoSeeder.RESERVATION_REMARKS)))
        .thenAnswer(
            invocation -> {
              actorDuringReservation.set(TenantContext.getCurrentUserId());
              return reservation();
            });

    Outcome outcome = seeder.seedFor(TENANT_ID);

    assertThat(outcome).isEqualTo(Outcome.SEEDED);

    // A standalone dyeing order for the lot's article: the reservation is its only input record.
    ArgumentCaptor<CreateWorkOrderRequest> created =
        ArgumentCaptor.forClass(CreateWorkOrderRequest.class);
    verify(workOrders).createWorkOrder(created.capture());
    CreateWorkOrderRequest request = created.getValue();
    assertThat(request.moduleType()).isEqualTo(WorkOrderModuleType.DYEING);
    assertThat(request.outputProductId()).isEqualTo(PRODUCT_ID);
    assertThat(request.fulfillmentType()).isEqualTo(FulfillmentType.INTERNAL);
    assertThat(request.salesOrderId()).isNull();
    assertThat(request.salesOrderLineId()).isNull();
    assertThat(request.tradingPartnerId()).isNull();
    assertThat(request.plannedQty()).isEqualByComparingTo("200");
    assertThat(request.unit()).isEqualTo("M");
    assertThat(request.notes())
        .startsWith(DyeingOrderDemoSeeder.ORDER_REFERENCE)
        .contains("LOT-24020", "Navy", "NAVY-01");

    // The demo-only route, in order, and only then the reservation.
    InOrder route = inOrder(workOrders, reservations);
    route.verify(workOrders).createWorkOrder(any(CreateWorkOrderRequest.class));
    route.verify(workOrders).changeStatus(ORDER_ID, WorkOrderStatus.PENDING_APPROVAL);
    route.verify(workOrders).changeStatus(ORDER_ID, WorkOrderStatus.APPROVED);
    route.verify(workOrders).changeStatus(ORDER_ID, WorkOrderStatus.SENT);
    route
        .verify(reservations)
        .reserve(
            eq(ORDER_ID),
            eq(LOT_ID),
            reservedUnitIds.capture(),
            eq(DyeingOrderDemoSeeder.RESERVATION_REMARKS));
    verify(workOrders, times(3)).changeStatus(any(), any());

    // Exactly rolls 01 to 08, by their identifiers; the other ten are not named.
    assertThat(reservedUnitIds.getValue())
        .containsExactlyElementsOf(
            DyeingOrderDemoSeeder.HELD_BARCODES.stream().map(rollIds::get).toList());

    // Made as Dylan Hue, and the seed's own actor is back afterwards.
    assertThat(actorDuringReservation.get()).isEqualTo(DYLAN_ID);
    assertThat(TenantContext.getCurrentUserId()).isEqualTo(SEED_ACTOR_ID);
  }

  @Test
  void heldBarcodesAreTheFirstEightRollsOfTheLot() {
    assertThat(DyeingOrderDemoSeeder.HELD_BARCODES)
        .containsExactly(
            "PM-24020-01",
            "PM-24020-02",
            "PM-24020-03",
            "PM-24020-04",
            "PM-24020-05",
            "PM-24020-06",
            "PM-24020-07",
            "PM-24020-08");
  }

  @Test
  void seedFor_leavesAnExistingOrderUntouched_whateverItsStatus() {
    when(workOrders.listWorkOrders(any(WorkOrderFilterRequest.class), any(Pageable.class)))
        .thenReturn(
            page(
                true,
                order(WorkOrderStatus.SENT, "Another dyeing order"),
                order(WorkOrderStatus.CANCELLED, DyeingOrderDemoSeeder.ORDER_DESCRIPTION)));

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.ALREADY_SEEDED);

    ArgumentCaptor<WorkOrderFilterRequest> filter =
        ArgumentCaptor.forClass(WorkOrderFilterRequest.class);
    verify(workOrders).listWorkOrders(filter.capture(), any(Pageable.class));
    assertThat(filter.getValue().moduleType()).isEqualTo(WorkOrderModuleType.DYEING);
    assertNothingWritten();
    // Not even read: a released reservation or a withdrawn roll must not bring the hold back.
    verifyNoInteractions(batches, users, userQueries, materials);
  }

  @Test
  void seedFor_findsAnExistingOrderOnALaterPage() {
    when(workOrders.listWorkOrders(any(WorkOrderFilterRequest.class), any(Pageable.class)))
        .thenReturn(
            page(false, order(WorkOrderStatus.SENT, "Another dyeing order")),
            page(true, order(WorkOrderStatus.SENT, DyeingOrderDemoSeeder.ORDER_DESCRIPTION)));

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.ALREADY_SEEDED);

    verify(workOrders, times(2))
        .listWorkOrders(any(WorkOrderFilterRequest.class), any(Pageable.class));
    assertNothingWritten();
  }

  @Test
  void seedFor_skipsWhenTheLotIsNotSeeded() {
    noDemoOrderYet();
    when(batches.findByBatchCode(DyeingOrderDemoSeeder.LOT_CODE)).thenReturn(Optional.empty());

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
  }

  @Test
  void seedFor_skipsACompanyWithoutDylanHue() {
    noDemoOrderYet();
    lotExists();
    activeUsers(user(UUID.randomUUID(), "Sandra", "Deal", true));

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
    verifyNoInteractions(userQueries, materials);
  }

  @Test
  void seedFor_skipsWhenDylanHuesAccountIsClosed() {
    noDemoOrderYet();
    lotExists();
    User closed = dylan();
    closed.setDeletedAt(Instant.parse("2026-12-01T09:00:00Z"));
    activeUsers(closed);

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
    verifyNoInteractions(userQueries, materials);
  }

  @Test
  void seedFor_neverUsesARealUserWhoSharesThePersonasName() {
    noDemoOrderYet();
    lotExists();
    // The company's owner is called Dylan Hue and may do everything, but is not the persona.
    activeUsers(user(UUID.randomUUID(), "Dylan", "Hue", false));

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
    verifyNoInteractions(userQueries, materials);
  }

  @Test
  void seedFor_reservesAsThePersonaWhenARealUserSharesHisName() {
    UUID namesakeId = UUID.randomUUID();
    noDemoOrderYet();
    lotExists();
    activeUsers(user(namesakeId, "Dylan", "Hue", false), dylan());
    dylanHolds(true, true);
    freeRolls(allRolls());
    orderIsCreated();
    AtomicReference<UUID> actorDuringReservation = new AtomicReference<>();
    when(reservations.reserve(
            eq(ORDER_ID), eq(LOT_ID), anyList(), eq(DyeingOrderDemoSeeder.RESERVATION_REMARKS)))
        .thenAnswer(
            invocation -> {
              actorDuringReservation.set(TenantContext.getCurrentUserId());
              return reservation();
            });

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SEEDED);

    assertThat(actorDuringReservation.get()).isEqualTo(DYLAN_ID).isNotEqualTo(namesakeId);
  }

  @Test
  void seedFor_choosesNobodyAmongSeveralPersonasOfThatName() {
    noDemoOrderYet();
    lotExists();
    activeUsers(dylan(), user(UUID.randomUUID(), "Dylan", "Hue", true));

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
    verifyNoInteractions(userQueries, materials);
  }

  @Test
  void seedFor_skipsWhenDylanHueCannotWriteProducts() {
    noDemoOrderYet();
    lotExists();
    dylanExists();
    dylanHolds(true, false);

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
    verifyNoInteractions(materials);
  }

  @Test
  void seedFor_skipsWhenDylanHueCannotReadProducts() {
    noDemoOrderYet();
    lotExists();
    dylanExists();
    dylanHolds(false, true);

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
  }

  @Test
  void seedFor_skipsWhenTheLotCannotBeReservedFrom() {
    noDemoOrderYet();
    lotExists();
    dylanExists();
    dylanHolds(true, true);
    when(materials.reservableUnits(eq(LOT_ID), eq("PM-24020-"), any(Pageable.class)))
        .thenReturn(
            new LotStockUnitChoicesDto(
                StockCapabilityDto.refused("BATCH_NOT_CONSUMABLE", "The lot cannot be used now"),
                List.of(),
                0,
                100,
                0,
                0));

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
  }

  @Test
  void seedFor_takesNoOtherRollWhenOneOfTheEightIsNotFree() {
    noDemoOrderYet();
    lotExists();
    dylanExists();
    dylanHolds(true, true);
    // Roll 03 is held or withdrawn; rolls 09 to 18 are free and must not stand in for it.
    freeRolls(allRolls().stream().filter(free -> !free.barcode().equals("PM-24020-03")).toList());

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
  }

  @Test
  void seedFor_skipsWhenTheEightRollsDoNotMeasureTwoHundredMetres() {
    noDemoOrderYet();
    lotExists();
    dylanExists();
    dylanHolds(true, true);
    freeRolls(
        allRolls().stream()
            .map(
                free -> free.barcode().equals("PM-24020-05") ? roll("PM-24020-05", "20.000") : free)
            .toList());

    assertThat(seeder.seedFor(TENANT_ID)).isEqualTo(Outcome.SKIPPED);

    assertNothingWritten();
  }

  @Test
  void seedFor_restoresTheSeedActorWhenTheReservationIsRefused() {
    noDemoOrderYet();
    lotExists();
    dylanExists();
    dylanHolds(true, true);
    freeRolls(allRolls());
    orderIsCreated();
    when(reservations.reserve(
            eq(ORDER_ID), eq(LOT_ID), anyList(), eq(DyeingOrderDemoSeeder.RESERVATION_REMARKS)))
        .thenThrow(new IllegalStateException("refused"));

    // The failure escapes, so the caller's transaction rolls the order back with everything else.
    assertThatThrownBy(() -> seeder.seedFor(TENANT_ID))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("refused");
    assertThat(TenantContext.getCurrentUserId()).isEqualTo(SEED_ACTOR_ID);
  }

  @Test
  void seedFor_refusesAnotherTenantsContext() {
    assertThatThrownBy(() -> seeder.seedFor(UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class);

    verifyNoInteractions(workOrders, reservations, materials, batches, users, userQueries);
  }

  @Test
  void seedFor_joinsTheCallersTransaction() throws NoSuchMethodException {
    Transactional transactional =
        DyeingOrderDemoSeeder.class
            .getMethod("seedFor", UUID.class)
            .getAnnotation(Transactional.class);

    // The rolls of a first seed are visible only inside the run that created them.
    assertThat(transactional).isNotNull();
    assertThat(transactional.propagation()).isEqualTo(Propagation.MANDATORY);
  }

  // ── Fixtures ────────────────────────────────────────────────────────────────

  private void noDemoOrderYet() {
    when(workOrders.listWorkOrders(any(WorkOrderFilterRequest.class), any(Pageable.class)))
        .thenReturn(page(true, order(WorkOrderStatus.SENT, "Another dyeing order")));
  }

  private void lotExists() {
    when(batches.findByBatchCode(DyeingOrderDemoSeeder.LOT_CODE))
        .thenReturn(
            Optional.of(
                BatchDto.builder()
                    .id(LOT_ID)
                    .productId(PRODUCT_ID)
                    .batchCode(DyeingOrderDemoSeeder.LOT_CODE)
                    .unit("M")
                    .build()));
  }

  /** The company's personas as {@code UserSeeder} leaves them, Dylan Hue among them. */
  private void dylanExists() {
    activeUsers(user(UUID.randomUUID(), "Frank", "Finch", true), dylan());
  }

  private void activeUsers(User... active) {
    when(users.findByTenantIdAndIsActiveTrue(TENANT_ID)).thenReturn(List.of(active));
  }

  private User dylan() {
    return user(DYLAN_ID, "Dylan", "Hue", true);
  }

  private static User user(UUID id, String firstName, String lastName, boolean demoSeed) {
    User user = User.builder().firstName(firstName).lastName(lastName).demoSeed(demoSeed).build();
    user.setId(id);
    return user;
  }

  private void dylanHolds(boolean read, boolean write) {
    when(userQueries.findUsersWithAction(TENANT_ID, PermissionKey.PRODUCTS_READ))
        .thenReturn(read ? Set.of(DYLAN_ID) : Set.of());
    when(userQueries.findUsersWithAction(TENANT_ID, PermissionKey.PRODUCTS_WRITE))
        .thenReturn(write ? Set.of(DYLAN_ID) : Set.of());
  }

  private void freeRolls(List<LotStockUnitChoiceDto> rolls) {
    when(materials.reservableUnits(eq(LOT_ID), eq("PM-24020-"), any(Pageable.class)))
        .thenReturn(
            new LotStockUnitChoicesDto(
                StockCapabilityDto.permitted(), rolls, 0, 100, rolls.size(), 1));
  }

  private List<LotStockUnitChoiceDto> allRolls() {
    return rollIds.keySet().stream().map(barcode -> roll(barcode, "25.000")).toList();
  }

  private LotStockUnitChoiceDto roll(String barcode, String metres) {
    return new LotStockUnitChoiceDto(
        rollIds.get(barcode),
        barcode,
        PackageType.ROLL,
        StockUnitStatus.AVAILABLE,
        false,
        new BigDecimal(metres),
        "M",
        new BigDecimal("25.000"),
        "KG",
        new BigDecimal(metres),
        "M");
  }

  private void orderIsCreated() {
    when(workOrders.createWorkOrder(any(CreateWorkOrderRequest.class)))
        .thenReturn(
            WorkOrderResponse.builder()
                .id(ORDER_ID)
                .workOrderNumber("WO-20261219-00001")
                .moduleType(WorkOrderModuleType.DYEING)
                .status(WorkOrderStatus.DRAFT)
                .build());
  }

  private WorkOrderStockReservationDto reservation() {
    return new WorkOrderStockReservationDto(
        UUID.randomUUID(),
        ORDER_ID,
        "WO-20261219-00001",
        LOT_ID,
        DyeingOrderDemoSeeder.LOT_CODE,
        new BigDecimal("200.000"),
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        new BigDecimal("200.000"),
        "M",
        ReservationStatus.ACTIVE,
        Instant.parse("2026-12-19T10:00:00Z"),
        DYLAN_ID,
        StockCapabilityDto.permitted(),
        List.of());
  }

  private static WorkOrderResponse order(WorkOrderStatus status, String notes) {
    return WorkOrderResponse.builder()
        .id(UUID.randomUUID())
        .moduleType(WorkOrderModuleType.DYEING)
        .status(status)
        .notes(notes)
        .build();
  }

  private static PagedResponse<WorkOrderResponse> page(boolean last, WorkOrderResponse... orders) {
    return PagedResponse.<WorkOrderResponse>builder().content(List.of(orders)).last(last).build();
  }

  private void assertNothingWritten() {
    verify(workOrders, never()).createWorkOrder(any(CreateWorkOrderRequest.class));
    verify(workOrders, never()).changeStatus(any(), any());
    verifyNoInteractions(reservations);
  }
}
