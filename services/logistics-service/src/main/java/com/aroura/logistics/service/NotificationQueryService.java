package com.aroura.logistics.service;

import com.aroura.logistics.dto.PageQuery;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class NotificationQueryService {
    private static final String FIELDS = "n.id,n.order_no,n.node,n.role,n.channel,n.content,n.language,n.status,"
            + "n.retry_count,n.next_retry_at,n.created_at,n.updated_at,n.trace_id";
    private final JdbcTemplate db;

    public NotificationQueryService(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> records(PageQuery page, String orderNo, String channel, String status) {
        QueryConditions q = new QueryConditions("n.is_deleted=0");
        q.equal("n.order_no", orderNo);
        q.equal("n.channel", channel);
        q.equal("n.status", status);
        return q.page(db, FIELDS, "notification_record n", "n", page);
    }

    public Map<String, Object> detail(long id) {
        List<Map<String, Object>> rows = db.queryForList("SELECT " + FIELDS
                + ",n.last_error FROM notification_record n WHERE n.is_deleted=0 AND n.id=?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> stats() {
        return db.queryForMap("SELECT COUNT(CASE WHEN created_at>=CURDATE() THEN 1 END) AS todayCount,"
                + " COUNT(DISTINCT channel) AS totalChannels,"
                + " COUNT(DISTINCT CASE WHEN created_at>=DATE_SUB(NOW(),INTERVAL 7 DAY) THEN order_no END) AS activeOrders,"
                + " COUNT(CASE WHEN status='PENDING' THEN 1 END) AS pendingCount,"
                + " COUNT(CASE WHEN status='SENT' THEN 1 END) AS submittedCount,"
                + " COUNT(CASE WHEN status='DISPATCHED' THEN 1 END) AS dispatchedCount,"
                + " COUNT(CASE WHEN status='FAILED' THEN 1 END) AS failedCount,"
                + " COUNT(CASE WHEN status='SKIPPED' THEN 1 END) AS skippedCount"
                + " FROM notification_record WHERE is_deleted=0");
    }
}
