package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Row;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The page statement sends each lot once and then its units (TD-171). Mapped back, every unit row
 * carries its lot's counters and a lot without units still gives one row, exactly as the former
 * left join did, so the assembly and every reason code are unchanged. The statement itself is
 * covered against PostgreSQL by the custody, lot, product and location integration tests.
 */
class LotCustodyRowsTest {

  private static final String[] COLUMNS = {
    "lot_id",
    "unit_id",
    "batch_code",
    "tracking_mode",
    "lot_status",
    "product_type",
    "lot_unit",
    "quantity",
    "consumed_quantity",
    "dispatched_quantity",
    "disposed_quantity",
    "product_id",
    "lot_location_id",
    "reserved_quantity",
    "unit_status",
    "unit_active",
    "location_id",
    "current_weight",
    "weight_unit",
    "length",
    "length_unit",
    "quality_disposition"
  };

  private static final UUID PRODUCT = UUID.randomUUID();
  private static final UUID STORE = UUID.randomUUID();

  @Test
  void unitRowsCarryTheirLotAndALotWithoutUnitsKeepsOneRow() throws SQLException {
    UUID empty = UUID.randomUUID();
    UUID bales = UUID.randomUUID();
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    UUID last = UUID.randomUUID();
    ResultSet page =
        page(
            lot(empty, "LOT-1", "QUANTITY", "100"),
            lot(bales, "LOT-2", "UNIT", "500"),
            unit(bales, first, "AVAILABLE", true, "250"),
            unit(bales, second, "IN_TRANSIT", null, "250"),
            lot(last, "LOT-3", "UNIT", "0"));

    List<Row> rows = LotCustodyEvidenceService.rows(page);

    assertThat(rows).hasSize(4);
    assertThat(rows.get(0).lotId()).isEqualTo(empty);
    assertThat(rows.get(0).unitId()).isNull();
    assertThat(rows.get(0).quantity()).isEqualByComparingTo("100");
    assertThat(rows.get(1).lotId()).isEqualTo(bales);
    assertThat(rows.get(1).unitId()).isEqualTo(first);
    assertThat(rows.get(1).lotCode()).isEqualTo("LOT-2");
    assertThat(rows.get(1).quantity()).isEqualByComparingTo("500");
    assertThat(rows.get(1).reserved()).isEqualByComparingTo("0");
    assertThat(rows.get(1).productId()).isEqualTo(PRODUCT);
    assertThat(rows.get(1).unitActive()).isTrue();
    assertThat(rows.get(1).locationId()).isEqualTo(STORE);
    assertThat(rows.get(1).currentWeight()).isEqualByComparingTo("250");
    assertThat(rows.get(1).weightUnit()).isEqualTo("KG");
    assertThat(rows.get(2).unitId()).isEqualTo(second);
    assertThat(rows.get(2).unitStatus()).isEqualTo("IN_TRANSIT");
    // An unknown activity flag stays unknown; it is never read as inactive.
    assertThat(rows.get(2).unitActive()).isNull();
    assertThat(rows.get(3).lotId()).isEqualTo(last);
    assertThat(rows.get(3).unitId()).isNull();
  }

  @Test
  void aUnitRowWithoutItsLotIsRefusedRatherThanGuessed() throws SQLException {
    ResultSet page = page(unit(UUID.randomUUID(), UUID.randomUUID(), "AVAILABLE", true, "250"));

    assertThatThrownBy(() -> LotCustodyEvidenceService.rows(page))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void anEmptyPageHasNoRows() throws SQLException {
    assertThat(LotCustodyEvidenceService.rows(page())).isEmpty();
  }

  private static Object[] lot(UUID id, String code, String mode, String quantity) {
    Object[] row = new Object[COLUMNS.length];
    row[0] = id;
    row[2] = code;
    row[3] = mode;
    row[4] = "AVAILABLE";
    row[5] = "FIBER";
    row[6] = "KG";
    row[7] = new BigDecimal(quantity);
    row[8] = BigDecimal.ZERO;
    row[9] = BigDecimal.ZERO;
    row[10] = BigDecimal.ZERO;
    row[11] = PRODUCT;
    row[12] = STORE;
    row[13] = BigDecimal.ZERO;
    return row;
  }

  private static Object[] unit(UUID lot, UUID id, String status, Boolean active, String kg) {
    Object[] row = new Object[COLUMNS.length];
    row[0] = lot;
    row[1] = id;
    row[14] = status;
    row[15] = active;
    row[16] = STORE;
    row[17] = new BigDecimal(kg);
    row[18] = "KG";
    row[21] = "RELEASED";
    return row;
  }

  /** A forward-only result set over the given rows, answering the getters the mapping uses. */
  private static ResultSet page(Object[]... rows) {
    int[] at = {-1};
    boolean[] lastWasNull = {false};
    return (ResultSet)
        Proxy.newProxyInstance(
            ResultSet.class.getClassLoader(),
            new Class<?>[] {ResultSet.class},
            (proxy, method, arguments) -> {
              switch (method.getName()) {
                case "next":
                  at[0]++;
                  return at[0] < rows.length;
                case "wasNull":
                  return lastWasNull[0];
                case "getObject", "getString", "getBigDecimal", "getBoolean":
                  Object value = rows[at[0]][(Integer) arguments[0] - 1];
                  lastWasNull[0] = value == null;
                  if (method.getName().equals("getBoolean")) {
                    return value != null && (Boolean) value;
                  }
                  return value;
                default:
                  throw new UnsupportedOperationException(method.getName());
              }
            });
  }
}
