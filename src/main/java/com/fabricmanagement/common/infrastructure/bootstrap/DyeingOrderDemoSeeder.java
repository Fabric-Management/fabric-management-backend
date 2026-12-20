package com.fabricmanagement.common.infrastructure.bootstrap;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.platform.user.app.UserQueryService;
import com.fabricmanagement.platform.user.domain.User;
import com.fabricmanagement.platform.user.infra.repository.UserRepository;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.batch.dto.BatchDto;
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
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderResponse;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Seeds the playground's one hard stock hold, made through a real owner (QC-STOP-2 §6 scenario 4,
 * EXE-D-006): a standalone {@code DYEING} work order for the gabardine article, sent, that holds
 * rolls {@code PM-24020-01} to {@code PM-24020-08} of {@code LOT-24020} (8 × 25 m = 200 m) through
 * {@link WorkOrderUnitReservationService}. The other ten rolls stay free and the lot carries no
 * quantity-only hold.
 *
 * <p><b>What the records say.</b> A work order has no input field, so the Ecru input is what the
 * reservation holds; the output colour, the approved Navy standard, is named in the order's
 * description only. The reservation is made as Dylan Hue, the dyehouse manager persona, and the
 * order is given no {@code OWNER} assignee: a quality withdrawal of one of these rolls is therefore
 * routed to him as the recorded reservation maker (EXE-D-004).
 *
 * <p><b>Route to {@code SENT}.</b> The approval policy is applied only to an order born from a
 * sales line, and nothing but the generic status command moves an approved order to {@code SENT}
 * (TD-42; the governed command is specified in WO-SUBMIT-1 and not built). This seed therefore uses
 * that command for {@code DRAFT → PENDING_APPROVAL → APPROVED → SENT}, as demo data only. Passing
 * through {@code APPROVED} raises the event planned costing listens to.
 *
 * <p><b>Guards.</b> The step is seeded once per company. The order's number is generated per day,
 * so its description opens with the stable reference {@link #ORDER_REFERENCE}; when an order with
 * that reference exists, the order, its reservation and its rolls are left exactly as they are,
 * including rolls a visitor has released since. Before anything is written the step checks that the
 * lot exists, that the company has exactly one active demo persona named Dylan Hue (a user {@link
 * UserSeeder} created and marked as demo seed; a real user who merely shares the name is never
 * used, and nobody is chosen among several), that he holds {@code products:read} and {@code
 * products:write} now (the same fresh evaluation the withdrawal routing applies), and that all
 * eight rolls are free, released stock measuring 200 m by the picker's own read. If any check fails
 * nothing is written and the reason is logged: a company without a dyehouse has no Dylan Hue
 * persona, and its lot stays wholly free.
 *
 * <p>Runs inside {@link SalesQuoteDemoSeeder#seedFor}'s transaction, on a first seed and on a
 * replay alike, so the rolls created by that run are visible. An unexpected failure here follows
 * that seeder's contract: it propagates and the run's transaction rolls back.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DyeingOrderDemoSeeder {

  /** What a run did. The reason for a skip is logged. */
  public enum Outcome {
    SEEDED,
    ALREADY_SEEDED,
    SKIPPED
  }

  static final String LOT_CODE = "LOT-24020";

  /** Stable identity of the demo order: every description of it opens with this reference. */
  static final String ORDER_REFERENCE = "PG-DYE-24020";

  static final String ORDER_DESCRIPTION =
      ORDER_REFERENCE
          + ": dye eight rolls of Ecru gabardine from "
          + LOT_CODE
          + " (200 m) to the "
          + SalesQuoteDemoSeeder.NAVY_SPEC.name()
          + " standard "
          + SalesQuoteDemoSeeder.NAVY_SPEC.code()
          + ".";

  static final String RESERVATION_REMARKS =
      ORDER_REFERENCE + ": Ecru input rolls for the Navy dyeing order.";

  /** The eight rolls the order holds, by the barcodes {@link SalesQuoteDemoSeeder} gives them. */
  static final List<String> HELD_BARCODES =
      IntStream.rangeClosed(1, 8).mapToObj(index -> String.format("PM-24020-%02d", index)).toList();

  static final BigDecimal HELD_METRES = new BigDecimal("200");
  static final String MAKER_FIRST_NAME = "Dylan";
  static final String MAKER_LAST_NAME = "Hue";

  /** The demo-only route; see the class comment (TD-42, WO-SUBMIT-1). */
  static final List<WorkOrderStatus> ROUTE_TO_SENT =
      List.of(WorkOrderStatus.PENDING_APPROVAL, WorkOrderStatus.APPROVED, WorkOrderStatus.SENT);

  private static final String BARCODE_PREFIX = "PM-24020-";
  private static final int PAGE_SIZE = 100;

  private final WorkOrderService workOrders;
  private final WorkOrderUnitReservationService reservations;
  private final WorkOrderMaterialQueryService materials;
  private final BatchService batches;
  private final UserRepository users;
  private final UserQueryService userQueries;

  @Transactional(propagation = Propagation.MANDATORY)
  public Outcome seedFor(UUID tenantId) {
    if (!Objects.equals(tenantId, TenantContext.requireTenantId())) {
      throw new IllegalArgumentException("The dyeing order demo requires its own tenant context");
    }
    if (demoOrderExists()) {
      log.info(
          "Dyeing order demo {} already exists for tenant {}: the order, its reservation and its"
              + " rolls are left as they are.",
          ORDER_REFERENCE,
          tenantId);
      return Outcome.ALREADY_SEEDED;
    }

    Optional<BatchDto> lot = batches.findByBatchCode(LOT_CODE);
    if (lot.isEmpty()) {
      log.warn(
          "Dyeing order demo skipped for tenant {}: lot {} is not seeded.", tenantId, LOT_CODE);
      return Outcome.SKIPPED;
    }
    UUID lotId = lot.get().getId();

    List<User> makers = makerPersonas(tenantId);
    if (makers.isEmpty()) {
      // Expected for a company without a dyehouse: its personas do not include him. A real user
      // who shares the name, the company's owner included, is not a substitute.
      log.info(
          "Dyeing order demo skipped for tenant {}: the company has no active demo persona {} {}"
              + " (dyehouse manager), so nobody could own the reservation. {} stays wholly free.",
          tenantId,
          MAKER_FIRST_NAME,
          MAKER_LAST_NAME,
          LOT_CODE);
      return Outcome.SKIPPED;
    }
    if (makers.size() > 1) {
      log.warn(
          "Dyeing order demo skipped for tenant {}: {} active demo personas are named {} {};"
              + " nobody is chosen among them.",
          tenantId,
          makers.size(),
          MAKER_FIRST_NAME,
          MAKER_LAST_NAME);
      return Outcome.SKIPPED;
    }
    UUID makerId = makers.getFirst().getId();
    List<String> missingPermissions =
        Stream.of(PermissionKey.PRODUCTS_READ, PermissionKey.PRODUCTS_WRITE)
            .filter(
                permission ->
                    !userQueries.findUsersWithAction(tenantId, permission).contains(makerId))
            .map(PermissionKey::key)
            .toList();
    if (!missingPermissions.isEmpty()) {
      log.warn(
          "Dyeing order demo skipped for tenant {}: {} {} does not hold {} now, so he could"
              + " neither make the reservation nor open a withdrawal notice for it.",
          tenantId,
          MAKER_FIRST_NAME,
          MAKER_LAST_NAME,
          missingPermissions);
      return Outcome.SKIPPED;
    }

    LotStockUnitChoicesDto free =
        materials.reservableUnits(lotId, BARCODE_PREFIX, PageRequest.of(0, PAGE_SIZE));
    if (!free.capability().allowed()) {
      log.warn(
          "Dyeing order demo skipped for tenant {}: lot {} cannot be reserved from now ({}).",
          tenantId,
          LOT_CODE,
          free.capability().reasonCode());
      return Outcome.SKIPPED;
    }
    Map<String, LotStockUnitChoiceDto> freeByBarcode =
        free.content().stream()
            .collect(
                Collectors.toMap(
                    LotStockUnitChoiceDto::barcode, Function.identity(), (first, second) -> first));
    List<String> notFree =
        HELD_BARCODES.stream().filter(barcode -> !freeByBarcode.containsKey(barcode)).toList();
    if (!notFree.isEmpty()) {
      log.warn(
          "Dyeing order demo skipped for tenant {}: rolls {} of lot {} are not free, released"
              + " stock. No other roll is taken in their place.",
          tenantId,
          notFree,
          LOT_CODE);
      return Outcome.SKIPPED;
    }
    List<LotStockUnitChoiceDto> rolls = HELD_BARCODES.stream().map(freeByBarcode::get).toList();
    Optional<BigDecimal> metres = metresOf(rolls);
    if (metres.isEmpty() || metres.get().compareTo(HELD_METRES) != 0) {
      log.warn(
          "Dyeing order demo skipped for tenant {}: the eight rolls of lot {} measure {} and not"
              + " {} m.",
          tenantId,
          LOT_CODE,
          metres.map(total -> total.toPlainString() + " m").orElse("no length in metres"),
          HELD_METRES.toPlainString());
      return Outcome.SKIPPED;
    }

    WorkOrderResponse order =
        workOrders.createWorkOrder(
            CreateWorkOrderRequest.builder()
                .outputProductId(lot.get().getProductId())
                .moduleType(WorkOrderModuleType.DYEING)
                .fulfillmentType(FulfillmentType.INTERNAL)
                .plannedQty(HELD_METRES)
                .unit(SalesQuoteDemoSeeder.BATCH_UNIT_METRES)
                .notes(ORDER_DESCRIPTION)
                .build());
    ROUTE_TO_SENT.forEach(status -> workOrders.changeStatus(order.id(), status));
    // No OWNER assignee is recorded for the order: the reservation maker is its only contact.
    WorkOrderStockReservationDto reservation =
        reserveAs(
            makerId, order.id(), lotId, rolls.stream().map(LotStockUnitChoiceDto::id).toList());
    log.info(
        "Seeded dyeing order demo {} for tenant {}: work order {} is {}, reservation {} holds {}"
            + " rolls ({} {}) of lot {} for {} {}.",
        ORDER_REFERENCE,
        tenantId,
        order.workOrderNumber(),
        WorkOrderStatus.SENT,
        reservation.reservationId(),
        rolls.size(),
        reservation.reservedQuantity(),
        reservation.unit(),
        LOT_CODE,
        MAKER_FIRST_NAME,
        MAKER_LAST_NAME);
    return Outcome.SEEDED;
  }

  /**
   * Whether this company already has the demo order, in any status. Read through the work-order
   * listing: the order's number is generated, so the reference in its description identifies it.
   */
  private boolean demoOrderExists() {
    WorkOrderFilterRequest dyeingOrders =
        new WorkOrderFilterRequest(
            null, WorkOrderModuleType.DYEING, null, null, null, null, null, null, null, null);
    int page = 0;
    PagedResponse<WorkOrderResponse> orders;
    do {
      orders =
          workOrders.listWorkOrders(
              dyeingOrders, PageRequest.of(page++, PAGE_SIZE, Sort.by("createdAt", "id")));
      if (orders.getContent().stream().anyMatch(DyeingOrderDemoSeeder::isDemoOrder)) {
        return true;
      }
    } while (!orders.isLast());
    return false;
  }

  /**
   * The company's active demo personas named Dylan Hue. The name alone does not identify him: the
   * persona is a user {@link UserSeeder} created, which it marks as demo seed.
   */
  private List<User> makerPersonas(UUID tenantId) {
    return users.findByTenantIdAndIsActiveTrue(tenantId).stream()
        .filter(user -> user.getDeletedAt() == null)
        .filter(User::isDemoSeed)
        .filter(
            user ->
                MAKER_FIRST_NAME.equals(user.getFirstName())
                    && MAKER_LAST_NAME.equals(user.getLastName()))
        .toList();
  }

  private static boolean isDemoOrder(WorkOrderResponse order) {
    return order.notes() != null && order.notes().startsWith(ORDER_REFERENCE);
  }

  /** The rolls' summed length, or empty when a roll has no quantity in metres. */
  private static Optional<BigDecimal> metresOf(List<LotStockUnitChoiceDto> rolls) {
    boolean inMetres =
        rolls.stream()
            .allMatch(
                roll ->
                    roll.quantity() != null
                        && SalesQuoteDemoSeeder.BATCH_UNIT_METRES.equals(roll.unit()));
    return inMetres
        ? Optional.of(
            rolls.stream()
                .map(LotStockUnitChoiceDto::quantity)
                .reduce(BigDecimal.ZERO, BigDecimal::add))
        : Optional.empty();
  }

  /**
   * Makes the reservation as its maker: the reservation command records the acting user of the
   * context on every unit link. The seed's own actor is put back whatever the command answers.
   */
  private WorkOrderStockReservationDto reserveAs(
      UUID makerId, UUID workOrderId, UUID lotId, List<UUID> unitIds) {
    UUID seedActor = TenantContext.getCurrentUserId();
    TenantContext.setCurrentUserId(makerId);
    try {
      return reservations.reserve(workOrderId, lotId, unitIds, RESERVATION_REMARKS);
    } finally {
      TenantContext.setCurrentUserId(seedActor);
    }
  }
}
