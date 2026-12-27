package com.aroura.logistics.service;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class DashboardQueryService {
    private final JdbcTemplate db;

    public DashboardQueryService(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> overview() {
        return db.queryForMap("SELECT COUNT(*) AS totalOrders,"
                + " COUNT(CASE WHEN created_at>=CURDATE() THEN 1 END) AS todayOrders,"
                + " COUNT(CASE WHEN " + OrderQueryService.IN_TRANSIT + " THEN 1 END) AS inTransit,"
                + " COUNT(CASE WHEN current_node='DELIVERED' THEN 1 END) AS delivered,"
                + " COUNT(CASE WHEN current_node IN " + OrderQueryService.ANOMALIES + " THEN 1 END) AS anomaly,"
                + " COUNT(CASE WHEN review_status='PENDING' AND current_node='CREATED' THEN 1 END) AS pending,"
                + " COUNT(CASE WHEN review_status='APPROVED' AND current_node='CREATED'"
                + " AND COALESCE(waybill_no,'')='' THEN 1 END) AS toShip,"
                + " COUNT(CASE WHEN sla_status='RISK' THEN 1 END) AS slaRisk,"
                + " COUNT(CASE WHEN sla_status='BREACHED' THEN 1 END) AS slaBreached,"
                + " COALESCE(SUM(CASE WHEN freight_currency='CNY' THEN freight_cost END),0) AS totalFreight,"
                + " (SELECT COUNT(*) FROM workorder WHERE is_deleted=0 AND status IN ('OPEN','PROCESSING','PUSHED'))"
                + " AS openWorkorders FROM logistics_order o WHERE o.is_deleted=0");
    }

    public List<Map<String, Object>> trend(int days) {
        return db.queryForList("SELECT DATE_FORMAT(created_at,'%Y-%m-%d') AS date, COUNT(*) AS cnt"
                + " FROM logistics_order WHERE is_deleted=0 AND created_at>=DATE_SUB(CURDATE(), INTERVAL ? DAY)"
                + " AND created_at<DATE_ADD(CURDATE(), INTERVAL 1 DAY) GROUP BY DATE_FORMAT(created_at,'%Y-%m-%d')"
                + " ORDER BY date", days - 1);
    }

    public List<Map<String, Object>> channels() {
        return db.queryForList("SELECT COALESCE(c.channel_name,'未分配') AS channel_name, COUNT(*) AS cnt"
                + " FROM logistics_order o LEFT JOIN carrier_channel c ON c.id=o.channel_id AND c.is_deleted=0"
                + " WHERE o.is_deleted=0 GROUP BY c.channel_name ORDER BY cnt DESC, c.channel_name");
    }

    public List<Map<String, Object>> carriers() {
        return db.queryForList("SELECT COALESCE(c.carrier_name,'未分配') AS carrier_name, COUNT(*) AS cnt"
                + " FROM logistics_order o LEFT JOIN carrier c ON c.id=o.carrier_id AND c.is_deleted=0"
                + " WHERE o.is_deleted=0 GROUP BY c.carrier_name ORDER BY cnt DESC, c.carrier_name");
    }
}
