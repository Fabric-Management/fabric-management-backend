package com.fabricmanagement.testsupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Upper bounds for tests that wait for asynchronous event listeners.
 *
 * <p>All listeners share one five-thread executor, and a seed fans out into hundreds of events.
 *
 * <p>A wait that takes a second on a developer machine took over 20 on a loaded CI runner.
 *
 * <p>A bound only costs time when the test would fail anyway, so these are generous.
 */
public final class AsyncWait {

  /** Upper bound for the listeners of one order: confirmation, cover, production. */
  public static final Duration LISTENERS = Duration.ofSeconds(90);

  /** Upper bound for everything a seeded playground tenant sets off. */
  public static final Duration SEEDED_TENANT = Duration.ofMinutes(4);

  private AsyncWait() {}

  /** Every event publication of the tenant has been delivered, and stays so for a moment. */
  public static void awaitTenantEventsSettled(JdbcTemplate jdbc, UUID tenantId) {
    await()
        .atMost(SEEDED_TENANT)
        .during(Duration.ofMillis(500))
        .untilAsserted(() -> assertThat(pendingPublications(jdbc, tenantId)).isEmpty());
  }

  /** The tenant's undelivered publications by listener, so a timeout names what is missing. */
  static List<String> pendingPublications(JdbcTemplate jdbc, UUID tenantId) {
    return jdbc.query(
        "SELECT listener_id, event_type, count(*) FROM event_publication"
            + " WHERE serialized_event LIKE ? AND completion_date IS NULL"
            + " GROUP BY listener_id, event_type ORDER BY listener_id, event_type",
        (row, index) -> row.getInt(3) + " x " + row.getString(1) + " <- " + row.getString(2),
        "%" + tenantId + "%");
  }
}
