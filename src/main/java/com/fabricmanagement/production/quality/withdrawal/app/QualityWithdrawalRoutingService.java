package com.fabricmanagement.production.quality.withdrawal.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.core.workorder.domain.AssigneeRole;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderAssignee;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderAssigneeRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import com.fabricmanagement.production.quality.withdrawal.api.QualityWithdrawalNoticePort;
import com.fabricmanagement.production.quality.withdrawal.api.SalesOrderWithdrawalRoutingPort;
import com.fabricmanagement.production.quality.withdrawal.app.port.WithdrawalRecipientDirectoryPort;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawal;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalUnit;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalRepository;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalUnitRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Decides who is told that stock was withdrawn (ADR-0016 D1, as approved for QC-STOP-1), what the
 * notice says, and records whether it was delivered.
 *
 * <p>Work order: the single planner recorded as its {@code OWNER}, else the person who made the
 * reservation, else the planning queue (holders of {@code production:claim}). Each must be an
 * active user of the tenant who holds {@code products:read} now. Sales order: an explicit owner of
 * the order, else the customer's current commercial representative, else the order's creator, else
 * the sales queue; sales answers that through {@link SalesOrderWithdrawalRoutingPort}. A system
 * identity never qualifies. Access is evaluated at delivery, not when the stock was reserved, and
 * the original reservation maker stays on the withdrawal.
 *
 * <p>The withdrawal is {@code DELIVERED} only when the hub accepted every recipient's in-app
 * notice. When nobody qualifies, or nothing was accepted, it stays {@code UNRESOLVED} with the
 * reason, visible to operations and routable again; the quality decision is already committed and
 * is not affected.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class QualityWithdrawalRoutingService implements QualityWithdrawalNoticePort {

  public static final String METHOD_ASSIGNED_PLANNER = "ASSIGNED_PLANNER";
  public static final String METHOD_RESERVATION_MAKER = "RESERVATION_MAKER";
  public static final String METHOD_PLANNING_QUEUE = "PLANNING_QUEUE";
  public static final String METHOD_SALES_ORDER_OWNER = "SALES_ORDER_OWNER";
  public static final String METHOD_COMMERCIAL_REPRESENTATIVE = "COMMERCIAL_REPRESENTATIVE";
  public static final String METHOD_ORDER_CREATOR = "ORDER_CREATOR";
  public static final String METHOD_SALES_QUEUE = "SALES_QUEUE";
  public static final String METHOD_NONE = "NO_ELIGIBLE_RECIPIENT";

  public static final String DETAIL_IN_APP_NOT_ACCEPTED = "IN_APP_NOT_ACCEPTED";

  public static final String REFERENCE_WORK_ORDER_WITHDRAWAL = "WORK_ORDER_WITHDRAWAL";
  public static final String REFERENCE_SALES_ORDER = "SALES_ORDER";

  private final QualityWithdrawalRepository withdrawals;
  private final QualityWithdrawalUnitRepository withdrawalUnits;
  private final StockUnitRepository stockUnits;
  private final BatchRepository batches;
  private final WorkOrderRepository workOrders;
  private final WorkOrderAssigneeRepository assignees;
  private final WithdrawalRecipientDirectoryPort directory;
  private final SalesOrderWithdrawalRoutingPort salesOrders;
  private final Clock clock;

  @Override
  @Transactional
  public Outcome deliver(UUID tenantId, UUID withdrawalId, NoticeSender sender) {
    // The row lock serialises the first delivery and a recovery request for the same withdrawal;
    // whichever comes second sees DELIVERED and sends nothing.
    QualityWithdrawal withdrawal =
        withdrawals.findByIdAndTenantIdForUpdate(withdrawalId, tenantId).orElse(null);
    if (withdrawal == null || withdrawal.isDelivered()) {
      return Outcome.SKIPPED;
    }
    Routing routing =
        withdrawal.isForWorkOrder()
            ? routeWorkOrder(tenantId, withdrawal)
            : routeSalesOrder(tenantId, withdrawal);
    Instant now = clock.instant();
    if (routing.recipients().isEmpty()) {
      withdrawal.routed(false, METHOD_NONE, routing.detail(), now);
      withdrawals.save(withdrawal);
      log.warn(
          "Quality withdrawal {} found nobody to notify (owner={}, reservation={}, detail={});"
              + " it stays UNRESOLVED for operations",
          withdrawal.getId(),
          withdrawal.getOwnerType(),
          withdrawal.getBatchReservationId(),
          routing.detail());
      return Outcome.UNRESOLVED;
    }

    int accepted = sender.send(notice(tenantId, withdrawal, routing));
    if (accepted == 0) {
      withdrawal.routed(false, routing.method(), DETAIL_IN_APP_NOT_ACCEPTED, now);
      withdrawals.save(withdrawal);
      log.warn(
          "Quality withdrawal {} resolved {} recipient(s) by {} but no in-app notice was accepted;"
              + " it stays UNRESOLVED and can be routed again",
          withdrawal.getId(),
          routing.recipients().size(),
          routing.method());
      return Outcome.UNRESOLVED;
    }
    if (accepted != routing.recipients().size()) {
      // Nothing of this attempt may commit: a retry would otherwise notify some people twice.
      throw new IllegalStateException(
          "Quality withdrawal "
              + withdrawal.getId()
              + ": "
              + accepted
              + " of "
              + routing.recipients().size()
              + " in-app notices accepted");
    }
    withdrawal.routed(true, routing.method(), routing.detail(), now);
    withdrawals.save(withdrawal);
    log.info(
        "Quality withdrawal {} delivered by {} to {} recipient(s)",
        withdrawal.getId(),
        routing.method(),
        accepted);
    return Outcome.DELIVERED;
  }

  private WithdrawalNotice notice(UUID tenantId, QualityWithdrawal withdrawal, Routing routing) {
    Map<String, String> payload = new LinkedHashMap<>();
    payload.put("ownerKind", routing.ownerKind());
    payload.put("ownerNumber", routing.ownerNumber());
    payload.put("outcome", withdrawal.getOutcome().name());
    describeStock(tenantId, withdrawal, payload);
    payload.put("referenceId", routing.referenceId().toString());
    payload.put("referenceType", routing.referenceType());
    payload.put("referenceDetailId", withdrawal.getId().toString());
    return new WithdrawalNotice(
        withdrawal.getId(),
        routing.recipients(),
        routing.method(),
        payload,
        routing.referenceId(),
        routing.referenceType(),
        withdrawal.getId());
  }

  /**
   * The work order's single responsible planner, else the reservation maker, else the planning
   * queue. Several planners recorded as owner are ambiguous: nobody is chosen among them and the
   * withdrawal records why, so the notice is never broadcast to all of them.
   */
  private Routing routeWorkOrder(UUID tenantId, QualityWithdrawal withdrawal) {
    UUID workOrderId = withdrawal.getWorkOrderId();
    String number =
        workOrders
            .findByIdAndTenantIdAndIsActiveTrue(workOrderId, tenantId)
            .map(WorkOrder::getWorkOrderNumber)
            .orElse("");
    // Whoever may open the work order now: active users of the tenant holding products:read.
    Set<UUID> readers = directory.activeUsersWith(tenantId, PermissionKey.PRODUCTS_READ);
    List<UUID> owners =
        assignees.findByWorkOrderIdAndIsActiveTrue(workOrderId).stream()
            .filter(assignee -> tenantId.equals(assignee.getTenantId()))
            .filter(assignee -> assignee.getRole() == AssigneeRole.OWNER)
            .map(WorkOrderAssignee::getUserId)
            .filter(java.util.Objects::nonNull)
            .distinct()
            .sorted()
            .toList();

    List<String> notes = new ArrayList<>();
    if (owners.size() == 1) {
      UUID planner = owners.getFirst();
      if (eligible(planner, readers)) {
        return workOrderRouting(
            List.of(planner), METHOD_ASSIGNED_PLANNER, null, number, workOrderId);
      }
      notes.add("assigned planner not eligible");
    } else if (owners.size() > 1) {
      notes.add(owners.size() + " planners recorded as owner; none chosen");
    }
    UUID maker = withdrawal.getReservationMakerId();
    if (eligible(maker, readers)) {
      return workOrderRouting(
          List.of(maker), METHOD_RESERVATION_MAKER, detail(notes), number, workOrderId);
    }
    notes.add("reservation maker not eligible");
    List<UUID> queue =
        directory.activeUsersWith(tenantId, PermissionKey.PRODUCTION_CLAIM).stream()
            .filter(user -> eligible(user, readers))
            .sorted()
            .toList();
    if (queue.isEmpty()) {
      notes.add("planning queue empty");
    }
    return workOrderRouting(queue, METHOD_PLANNING_QUEUE, detail(notes), number, workOrderId);
  }

  private static Routing workOrderRouting(
      List<UUID> recipients, String method, String detail, String number, UUID workOrderId) {
    return new Routing(
        recipients,
        method,
        detail,
        "WORK_ORDER",
        number,
        workOrderId,
        REFERENCE_WORK_ORDER_WITHDRAWAL);
  }

  private Routing routeSalesOrder(UUID tenantId, QualityWithdrawal withdrawal) {
    UUID salesOrderId = withdrawal.getSalesOrderId();
    var resolved = salesOrders.resolve(tenantId, salesOrderId);
    if (resolved.isEmpty()) {
      return new Routing(
          List.of(),
          METHOD_SALES_QUEUE,
          "sales order not found",
          "SALES_ORDER",
          "",
          salesOrderId,
          REFERENCE_SALES_ORDER);
    }
    var order = resolved.get();
    String number = order.orderNumber() == null ? "" : order.orderNumber();
    List<String> notes = new ArrayList<>();
    if (order.explicitOwnerRecorded() && order.explicitOwner().isEmpty()) {
      notes.add("order owner not eligible");
    }
    String method;
    List<UUID> recipients;
    if (person(order.explicitOwner()).isPresent()) {
      method = METHOD_SALES_ORDER_OWNER;
      recipients = List.of(order.explicitOwner().get());
    } else if (person(order.representative()).isPresent()) {
      method = METHOD_COMMERCIAL_REPRESENTATIVE;
      recipients = List.of(order.representative().get());
    } else if (person(order.creator()).isPresent()) {
      method = METHOD_ORDER_CREATOR;
      recipients = List.of(order.creator().get());
      notes.add("no eligible representative");
    } else {
      method = METHOD_SALES_QUEUE;
      recipients = withoutSystemIdentities(order.queue()).stream().sorted().toList();
      notes.add("no eligible representative or creator");
      if (recipients.isEmpty()) {
        notes.add("sales queue empty");
      }
    }
    return new Routing(
        recipients,
        method,
        detail(notes),
        "SALES_ORDER",
        number,
        salesOrderId,
        REFERENCE_SALES_ORDER);
  }

  private static Optional<UUID> person(Optional<UUID> candidate) {
    return candidate.filter(user -> !isSystemIdentity(user));
  }

  private static String detail(List<String> notes) {
    return notes.isEmpty() ? null : String.join("; ", notes);
  }

  /** Lot code, the kind of unit and every withdrawn unit with what the reservation held of it. */
  private void describeStock(
      UUID tenantId, QualityWithdrawal withdrawal, Map<String, String> payload) {
    payload.put(
        "batchCode",
        batches
            .findByTenantIdAndIdInAndIsActiveTrue(tenantId, List.of(withdrawal.getBatchId()))
            .stream()
            .findFirst()
            .map(Batch::getBatchCode)
            .orElse(""));
    List<QualityWithdrawalUnit> rows =
        withdrawalUnits.findByTenantIdAndWithdrawalIdIn(tenantId, List.of(withdrawal.getId()));
    Map<UUID, StockUnit> units =
        rows.isEmpty()
            ? Map.of()
            : stockUnits
                .findByTenantIdAndIdInAndIsActiveTrue(
                    tenantId, rows.stream().map(QualityWithdrawalUnit::getStockUnitId).toList())
                .stream()
                .collect(Collectors.toMap(StockUnit::getId, Function.identity()));
    Set<PackageType> kinds =
        units.values().stream().map(StockUnit::getPackageType).collect(Collectors.toSet());
    payload.put("unitKind", kinds.size() == 1 ? kinds.iterator().next().name() : "UNIT");
    payload.put(
        "units",
        rows.stream()
            .filter(row -> units.containsKey(row.getStockUnitId()))
            .map(
                row ->
                    units.get(row.getStockUnitId()).getBarcode()
                        + " ("
                        + row.getQuantity().stripTrailingZeros().toPlainString()
                        + " "
                        + row.getUnit().toLowerCase(Locale.ROOT)
                        + ")")
            .sorted()
            .collect(Collectors.joining(", ")));
  }

  private static boolean eligible(UUID user, Set<UUID> readers) {
    return user != null && !isSystemIdentity(user) && readers.contains(user);
  }

  private static List<UUID> withoutSystemIdentities(List<UUID> users) {
    return users.stream().filter(user -> user != null && !isSystemIdentity(user)).toList();
  }

  private static boolean isSystemIdentity(UUID user) {
    return SystemUser.ID.equals(user) || TenantContext.SYSTEM_ACTOR_ID.equals(user);
  }

  private record Routing(
      List<UUID> recipients,
      String method,
      String detail,
      String ownerKind,
      String ownerNumber,
      UUID referenceId,
      String referenceType) {}
}
