package com.fabricmanagement.production.core.stockunit.app;

import jakarta.persistence.EntityManager;
import java.util.Collection;
import java.util.Map;
import org.hibernate.FlushMode;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.stat.spi.StatisticsImplementor;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Plain JDBC reads on the Hibernate session's own connection, for the derived stock reads
 * (STOCK-BALANCE-1, TD-171). The connection is the one the session already holds, so it carries the
 * tenant for row security and the transaction's snapshot; it is never closed here. For thousands of
 * rows Hibernate's per-value extraction was the larger part of the read.
 *
 * <p>Pending changes are flushed first, as a Hibernate native query would. A collection parameter
 * is bound as one uuid array, so a statement keeps the same text whatever the number of ids. Each
 * statement is counted in Hibernate's statistics like its own, so statement counts stay complete.
 */
final class SessionJdbc {

  private SessionJdbc() {}

  static <T> T query(
      EntityManager entityManager,
      String sql,
      Map<String, Object> parameters,
      ResultSetExtractor<T> extractor) {
    SessionImplementor session = entityManager.unwrap(SessionImplementor.class);
    if (session.getHibernateFlushMode() != FlushMode.MANUAL && session.isDirty()) {
      session.flush();
    }
    StatisticsImplementor statistics = session.getFactory().getStatistics();
    if (statistics.isStatisticsEnabled()) {
      statistics.prepareStatement();
      statistics.closeStatement();
    }
    return session.doReturningWork(
        connection -> {
          MapSqlParameterSource bound = new MapSqlParameterSource();
          for (Map.Entry<String, Object> parameter : parameters.entrySet()) {
            Object value = parameter.getValue();
            bound.addValue(
                parameter.getKey(),
                value instanceof Collection<?> ids
                    ? connection.createArrayOf("uuid", ids.toArray())
                    : value);
          }
          return new NamedParameterJdbcTemplate(new SingleConnectionDataSource(connection, true))
              .query(sql, bound, extractor);
        });
  }
}
