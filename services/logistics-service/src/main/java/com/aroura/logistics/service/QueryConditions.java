package com.aroura.logistics.service;

import com.aroura.logistics.dto.PageQuery;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;

final class QueryConditions {
    private final StringBuilder where = new StringBuilder(" WHERE ");
    private final List<Object> args = new ArrayList<>();

    QueryConditions(String initial) {
        where.append(initial);
    }

    void and(String condition, Object... values) {
        where.append(" AND ").append(condition);
        Collections.addAll(args, values);
    }

    void equal(String field, Object value) {
        if (value != null && StringUtils.hasText(value.toString())) {
            and(field + " = ?", value);
        }
    }

    String sql() {
        return where.toString();
    }

    Object[] params() {
        return args.toArray();
    }

    Map<String, Object> page(JdbcTemplate db, String columns, String from, String alias, PageQuery query) {
        if (query.getStartDate() != null) {
            and(alias + ".created_at >= ?", query.getStartDate());
        }
        if (query.getEndDate() != null) {
            and(alias + ".created_at < ?", query.getEndDate().plusDays(1));
        }
        String base = " FROM " + from + sql();
        Long count = db.queryForObject("SELECT COUNT(*)" + base, Long.class, params());
        args.add(query.limit());
        args.add(query.offset());
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT " + columns + base + " ORDER BY " + alias + ".id DESC LIMIT ? OFFSET ?", params());
        return query.result(count == null ? 0 : count, rows);
    }
}
