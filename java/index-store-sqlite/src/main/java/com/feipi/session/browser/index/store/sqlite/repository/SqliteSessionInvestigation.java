package com.feipi.session.browser.index.store.sqlite.repository;

import com.feipi.session.browser.index.api.query.SessionInvestigationTarget;
import com.feipi.session.browser.index.store.sqlite.util.SqliteSqlUtils;
import com.feipi.session.browser.index.store.sqlite.util.SqliteSqlUtils.WhereClauses;
import com.feipi.session.browser.query.api.SessionInvestigationFilter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Sessions 查询使用同一调用谓词选择会话、候选模型及精确目标。 */
final class SqliteSessionInvestigation {
  private SqliteSessionInvestigation() {}

  static String predicates(SessionInvestigationFilter filter, List<Object> params) {
    var clauses = new ArrayList<String>();
    if (!filter.callModel().isEmpty()) {
      clauses.add("facts.model = ?");
      params.add(filter.callModel());
    }
    if (filter.from() != null) {
      clauses.add("facts.call_day >= ?");
      params.add(filter.from().toString());
    }
    if (filter.through() != null) {
      clauses.add("facts.call_day <= ?");
      params.add(filter.through().toString());
    }
    if (filter.observedToolFailure()) clauses.add("facts.failed_tool_id IS NOT NULL");
    return clauses.isEmpty() ? "" : " AND " + String.join(" AND ", clauses);
  }

  static List<String> callModels(
      Connection connection, WhereClauses sessions, SessionInvestigationFilter filter)
      throws SQLException {
    var params = new ArrayList<>(sessions.params());
    String sessionScope = sessions.whereFragment();
    String sql =
        "SELECT DISTINCT facts.model FROM session_calls facts WHERE facts.model <> ''"
            + " AND facts.session_key IN (SELECT session_key FROM sessions "
            + sessionScope
            + ")"
            + predicates(
                new SessionInvestigationFilter(
                    filter.from(), filter.through(), "", filter.observedToolFailure()),
                params)
            + " ORDER BY LOWER(facts.model), facts.model";
    try (var statement = connection.prepareStatement(sql)) {
      SqliteSqlUtils.bindParams(statement, params, 1);
      try (var rows = statement.executeQuery()) {
        var models = new ArrayList<String>();
        while (rows.next()) models.add(rows.getString(1));
        return List.copyOf(models);
      }
    }
  }

  static Map<String, SessionInvestigationTarget> targets(
      Connection connection, SessionInvestigationFilter filter, List<String> sessionKeys)
      throws SQLException {
    var params = new ArrayList<Object>(sessionKeys);
    String keys = String.join(",", Collections.nCopies(sessionKeys.size(), "?"));
    String sql =
        "SELECT session_key, call_id, failed_tool_id FROM ("
            + "SELECT facts.*, ROW_NUMBER() OVER (PARTITION BY session_key ORDER BY call_index, call_id) AS choice"
            + " FROM session_calls facts WHERE facts.session_key IN ("
            + keys
            + ")"
            + predicates(filter, params)
            + ") WHERE choice = 1";
    try (var statement = connection.prepareStatement(sql)) {
      SqliteSqlUtils.bindParams(statement, params, 1);
      try (var rows = statement.executeQuery()) {
        var targets = new HashMap<String, SessionInvestigationTarget>();
        while (rows.next()) {
          targets.put(
              rows.getString(1),
              new SessionInvestigationTarget(
                  rows.getString(2), filter.observedToolFailure() ? rows.getString(3) : ""));
        }
        return Map.copyOf(targets);
      }
    }
  }
}
