package com.fabricmanagement.production.core.batch.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.testsupport.PostgresImage;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * STOCK-BALANCE-1 slice 1: the shipped rollback of the lot exit counters, run in an isolated
 * database the way psql runs a file without ON_ERROR_STOP: one statement at a time, going on after
 * an error. A refused rollback must keep the counters, their data and the constraints.
 */
@Testcontainers
class LotExitCountersRollbackIT {
  @Container static final PostgreSQLContainer<?> POSTGRES = PostgresImage.container();
  private static final String MIGRATION = "V20261220063000__lot_exit_counters.sql";
  private static final String ROLLBACK = "V20261220063000_ROLLBACK__lot_exit_counters.sql";
  private final UUID lot = UUID.randomUUID();
  private String database;
  private String url;

  @BeforeEach
  void createPreSliceDatabase() throws Exception {
    database = "exits_" + UUID.randomUUID().toString().replace("-", "");
    try (var connection = containerConnection();
        var sql = connection.createStatement()) {
      sql.execute("CREATE DATABASE " + database);
    }
    url =
        "jdbc:postgresql://"
            + POSTGRES.getHost()
            + ":"
            + POSTGRES.getMappedPort(5432)
            + "/"
            + database;
    try (var connection = owner();
        var sql = connection.createStatement()) {
      // Only the pre-slice columns and constraints the migration touches are fixtures. The
      // counters, the new constraints and the rollback guard come from the shipped files.
      sql.execute("CREATE SCHEMA production");
      sql.execute(
          "CREATE TABLE production.production_execution_batch ("
              + "id uuid PRIMARY KEY,"
              + " quantity numeric(15,3) NOT NULL,"
              + " reserved_quantity numeric(15,3) NOT NULL DEFAULT 0,"
              + " consumed_quantity numeric(15,3) NOT NULL DEFAULT 0,"
              + " waste_quantity numeric(15,3) NOT NULL DEFAULT 0,"
              + " CONSTRAINT ck_qty_nonneg CHECK (quantity >= 0 AND reserved_quantity >= 0"
              + " AND consumed_quantity >= 0 AND waste_quantity >= 0),"
              + " CONSTRAINT ck_qty_bounds"
              + " CHECK (reserved_quantity + consumed_quantity <= quantity),"
              + " CONSTRAINT ck_waste_within_consumed"
              + " CHECK (waste_quantity <= consumed_quantity))");
      sql.execute(
          "CREATE TABLE production.production_execution_inventory_transaction ("
              + "id uuid PRIMARY KEY DEFAULT gen_random_uuid(),"
              + " batch_id uuid NOT NULL,"
              + " transaction_type varchar(30) NOT NULL,"
              + " CONSTRAINT ck_inv_txn_type_valid CHECK (transaction_type IN ("
              + "'RECEIPT', 'CONSUMPTION', 'WASTE', 'ADJUSTMENT', 'TRANSFER', 'RETURN', 'SAMPLE',"
              + " 'RESERVATION', 'RESERVATION_RELEASE', 'SPLIT_OUT', 'SPLIT_IN', 'TRANSFER_OUT',"
              + " 'TRANSFER_IN', 'QUALITY_TEST', 'SHIPMENT_DISPATCH', 'SHIPMENT_RETURN')))");
      sql.execute(resource("migration", MIGRATION));
    }
  }

  @AfterEach
  void dropIsolatedDatabase() throws Exception {
    if (database != null) {
      try (var connection = containerConnection();
          var sql = connection.createStatement()) {
        sql.execute("DROP DATABASE " + database + " WITH (FORCE)");
      }
    }
  }

  @Test
  void aRefusedRollbackKeepsTheCountersTheirDataAndTheConstraints() throws Exception {
    try (var connection = owner();
        var sql = connection.createStatement()) {
      // 100 kg: 10 held, 20 consumed (3 process loss), 30 dispatched, 5 destroyed.
      sql.executeUpdate(
          "INSERT INTO production.production_execution_batch (id, quantity, reserved_quantity,"
              + " consumed_quantity, waste_quantity, dispatched_quantity, disposed_quantity)"
              + " VALUES ('"
              + lot
              + "', 100, 10, 20, 3, 30, 5)");

      runLikePsql(connection, resource("rollback", ROLLBACK));

      assertThat(exitColumns(connection)).isEqualTo(2);
      assertThat(
              scalar(
                  connection,
                  "SELECT count(*) FROM production.production_execution_batch"
                      + " WHERE dispatched_quantity = 30 AND disposed_quantity = 5"))
          .isEqualTo(1);
      assertThat(constraint(connection, "ck_qty_bounds")).contains("dispatched_quantity");
      assertThat(constraint(connection, "ck_qty_nonneg")).contains("disposed_quantity");
      assertThat(constraint(connection, "ck_inv_txn_type_valid")).contains("DISPOSAL");
    }
  }

  @Test
  void aDisposalMovementAloneRefusesTheRollback() throws Exception {
    try (var connection = owner();
        var sql = connection.createStatement()) {
      sql.executeUpdate(
          "INSERT INTO production.production_execution_batch (id, quantity) VALUES ('"
              + lot
              + "', 100)");
      sql.executeUpdate(
          "INSERT INTO production.production_execution_inventory_transaction"
              + " (batch_id, transaction_type) VALUES ('"
              + lot
              + "', 'DISPOSAL')");

      runLikePsql(connection, resource("rollback", ROLLBACK));

      assertThat(exitColumns(connection)).isEqualTo(2);
      assertThat(constraint(connection, "ck_inv_txn_type_valid")).contains("DISPOSAL");
      assertThat(
              scalar(
                  connection,
                  "SELECT count(*) FROM production.production_execution_inventory_transaction"
                      + " WHERE transaction_type = 'DISPOSAL'"))
          .isEqualTo(1);
    }
  }

  @Test
  void aRefusalIsReportedWhenTheFileRunsAsOneRequest() throws Exception {
    try (var seed = owner();
        var sql = seed.createStatement()) {
      sql.executeUpdate(
          "INSERT INTO production.production_execution_batch (id, quantity, disposed_quantity)"
              + " VALUES ('"
              + lot
              + "', 100, 5)");
    }
    try (var connection = owner();
        var sql = connection.createStatement()) {
      assertThatThrownBy(() -> sql.execute(resource("rollback", ROLLBACK)))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("rollback refused");
    }
    try (var connection = owner()) {
      assertThat(exitColumns(connection)).isEqualTo(2);
    }
  }

  @Test
  void withNoExitRecordedTheRollbackRestoresThePreSliceSchema() throws Exception {
    try (var connection = owner();
        var sql = connection.createStatement()) {
      sql.executeUpdate(
          "INSERT INTO production.production_execution_batch (id, quantity, reserved_quantity,"
              + " consumed_quantity, waste_quantity) VALUES ('"
              + lot
              + "', 100, 10, 20, 3)");

      runLikePsql(connection, resource("rollback", ROLLBACK));

      assertThat(exitColumns(connection)).isZero();
      assertThat(constraint(connection, "ck_qty_bounds")).doesNotContain("dispatched_quantity");
      assertThat(constraint(connection, "ck_qty_nonneg")).doesNotContain("disposed_quantity");
      assertThat(constraint(connection, "ck_inv_txn_type_valid")).doesNotContain("DISPOSAL");
      assertThat(
              scalar(
                  connection,
                  "SELECT count(*) FROM production.production_execution_batch"
                      + " WHERE quantity = 100 AND consumed_quantity = 20"))
          .isEqualTo(1);
    }
  }

  /** Runs a script as psql does without ON_ERROR_STOP: each statement alone, errors passed over. */
  private static void runLikePsql(Connection connection, String script) throws SQLException {
    connection.setAutoCommit(true);
    for (String statement : statements(script)) {
      try (var sql = connection.createStatement()) {
        sql.execute(statement);
      } catch (SQLException passedOver) {
        // psql prints the error and goes on with the next statement.
      }
    }
  }

  /** Splits on the semicolons that end statements: none inside a dollar-quoted body counts. */
  private static List<String> statements(String script) {
    String code = script.replaceAll("(?m)--.*$", "");
    List<String> statements = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    boolean inDollarBody = false;
    for (int index = 0; index < code.length(); index++) {
      if (code.startsWith("$$", index)) {
        inDollarBody = !inDollarBody;
        current.append("$$");
        index++;
        continue;
      }
      char character = code.charAt(index);
      if (character == ';' && !inDollarBody) {
        if (!current.toString().isBlank()) {
          statements.add(current.toString().trim());
        }
        current.setLength(0);
      } else {
        current.append(character);
      }
    }
    if (!current.toString().isBlank()) {
      statements.add(current.toString().trim());
    }
    return statements;
  }

  private static int exitColumns(Connection connection) throws SQLException {
    return scalar(
        connection,
        "SELECT count(*) FROM information_schema.columns"
            + " WHERE table_schema = 'production' AND table_name = 'production_execution_batch'"
            + " AND column_name IN ('dispatched_quantity', 'disposed_quantity')");
  }

  private static String constraint(Connection connection, String name) throws SQLException {
    try (var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = '"
                    + name
                    + "'")) {
      rows.next();
      return rows.getString(1);
    }
  }

  private static String resource(String directory, String name) throws Exception {
    return new ClassPathResource("db/" + directory + "/" + name)
        .getContentAsString(StandardCharsets.UTF_8);
  }

  private static int scalar(Connection connection, String query) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      rows.next();
      return rows.getInt(1);
    }
  }

  private Connection owner() throws SQLException {
    return DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
  }

  private static Connection containerConnection() throws SQLException {
    return DriverManager.getConnection(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
  }
}
