package com.aroura.logistics.service;

import com.aroura.logistics.dto.OrderQuery;
import com.aroura.sentinel.logistics.enums.LogisticsNode;
import com.aroura.sentinel.logistics.enums.SlaStatus;
import com.aroura.sentinel.web.vo.CurrentUserVO;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 订单查询（行级数据隔离）。
 * <p>
 * MERCHANT 角色只能看到「归属自己的商户」的订单：auth 已独立分库，无法跨库 JOIN sentinel_user，
 * 改为按 merchant.owner_username（冗余列，一次性回填）过滤；其余角色可见全部。
 *
 * @author sentinel-ms
 */
@Service
public class OrderQueryService {

    private static final String COLS =
            "o.id,o.order_no,o.merchant_id,o.merchant_name,o.current_node,o.sla_status,o.destination_country,"
            + "o.channel_id,c.channel_name,o.waybill_no,o.review_status,o.freight_cost,o.freight_currency,"
            + "o.declared_value,o.declared_currency,o.items_json,o.promise_eta,o.created_at";
    private static final String ORDERS = "logistics_order o LEFT JOIN carrier_channel c "
            + "ON c.id=o.channel_id AND c.is_deleted=0";
    static final String ANOMALIES = "('CUSTOMS_DELAY','DELIVERY_FAILED','LOST','RETURNED')";

    static final String IN_TRANSIT = "o.waybill_no<>'' AND o.current_node NOT IN ('DELIVERED','CANCELED')"
            + " AND o.current_node NOT IN " + ANOMALIES;

    private final JdbcTemplate jdbcTemplate;

    public OrderQueryService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private QueryConditions scope(CurrentUserVO user) {
        QueryConditions q = new QueryConditions("o.is_deleted=0");
        if ("MERCHANT".equals(user.getRole())) {
            String name = user.getUsername();
            if (name == null || name.trim().isEmpty()) {
                q.and("1=0");
            } else {
                q.and("o.merchant_id IN (SELECT id FROM merchant WHERE owner_username=? AND is_deleted=0)", name.trim());
            }
        }
        return q;
    }

    public Map<String, Object> list(CurrentUserVO user, OrderQuery filter) {
        QueryConditions q = scope(user);
        q.equal("o.merchant_id", filter.getMerchantId());
        q.equal("o.channel_id", filter.getChannelId());
        q.equal("o.sla_status", filter.getSlaStatus());
        if ("ANOMALY".equals(filter.getNode())) {
            q.and("o.current_node IN " + ANOMALIES);
        } else if ("SHIPPED".equals(filter.getNode())) {
            q.and(IN_TRANSIT);
        } else {
            q.equal("o.current_node", filter.getNode());
        }
        if (filter.getKeyword() != null && !filter.getKeyword().trim().isEmpty()) {
            String keyword = filter.getKeyword().trim();
            q.and("(LOCATE(?, o.order_no)>0 OR LOCATE(?, o.merchant_name)>0)", keyword, keyword);
        }
        if (filter.getHasWaybill() != null) {
            q.and(filter.getHasWaybill() ? "o.waybill_no IS NOT NULL AND o.waybill_no<>'' AND o.current_node<>'CANCELED'"
                    : "(o.waybill_no IS NULL OR o.waybill_no='')");
        }
        return q.page(jdbcTemplate, COLS, ORDERS, "o", filter);
    }

    public Map<String, Object> detail(CurrentUserVO user, String orderNo) {
        QueryConditions q = scope(user);
        q.and("o.order_no=?", orderNo);
        String sql = "SELECT " + COLS + ",o.buyer_id,o.buyer_language,o.buyer_city,o.buyer_postal,"
                + "CASE WHEN CHAR_LENGTH(o.buyer_phone)>=7 THEN CONCAT(LEFT(o.buyer_phone,3),'****',RIGHT(o.buyer_phone,4))"
                + " ELSE '***' END AS buyer_phone, IF(o.buyer_address IS NULL,NULL,'***') AS buyer_address,"
                + "o.carrier_id,r.carrier_name,o.warehouse_id,w.warehouse_name,o.reviewed_at,o.reviewed_by,o.reject_reason,"
                + "o.business_notes,o.updated_at FROM " + ORDERS
                + " LEFT JOIN carrier r ON r.id=o.carrier_id AND r.is_deleted=0"
                + " LEFT JOIN warehouse w ON w.id=o.warehouse_id AND w.is_deleted=0" + q.sql();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, q.params());
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> tracks(CurrentUserVO user, String orderNo) {
        QueryConditions q = scope(user);
        q.and("o.order_no=?", orderNo);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT t.id,t.order_no,t.node,t.raw_status,t.raw_desc,t.location,t.carrier_code,t.track_time "
                + "FROM logistics_order o LEFT JOIN logistics_track t ON t.order_no=o.order_no AND t.is_deleted=0"
                + q.sql() + " ORDER BY t.track_time,t.id", q.params());
        if (rows.isEmpty()) return null;
        if (rows.get(0).get("id") == null) rows.clear();
        return rows;
    }

    public Map<String, Object> options(CurrentUserVO user) {
        QueryConditions q = scope(user);
        Map<String, Object> result = new HashMap<>();
        result.put("merchants", jdbcTemplate.queryForList("SELECT DISTINCT m.id,m.merchant_name FROM logistics_order o "
                + "JOIN merchant m ON m.id=o.merchant_id AND m.is_deleted=0" + q.sql() + " ORDER BY m.id", q.params()));
        result.put("channels", jdbcTemplate.queryForList("SELECT DISTINCT c.id,c.channel_name FROM logistics_order o "
                + "JOIN carrier_channel c ON c.id=o.channel_id AND c.is_deleted=0" + q.sql() + " ORDER BY c.id", q.params()));
        List<Map<String, String>> nodes = new ArrayList<>();
        for (LogisticsNode node : LogisticsNode.values()) {
            Map<String, String> option = new HashMap<>();
            option.put("codeEn", node.getCodeEn());
            option.put("description", node.getDescription());
            nodes.add(option);
        }
        result.put("nodes", nodes);
        result.put("slaStatuses", SlaStatus.values());
        return result;
    }
}
