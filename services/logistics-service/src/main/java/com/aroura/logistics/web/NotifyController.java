package com.aroura.logistics.web;

import java.util.HashMap;
import java.util.Map;

import javax.validation.Valid;
import javax.validation.constraints.NotBlank;
import com.aroura.logistics.dto.PageQuery;
import com.aroura.sentinel.logistics.context.SentinelContext;
import com.aroura.logistics.service.NotificationQueryService;
import com.aroura.sentinel.common.vo.BasicResultVO;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import javax.validation.constraints.Pattern;
import javax.validation.constraints.Size;

import com.aroura.sentinel.web.annotation.RequireRole;
import com.aroura.logistics.service.LogisticsNotifyService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 通知闭环触发（logistics-service）。
 * 纵向切片验收用：手动触发一次「订单节点通知」，观察
 * notification_record(logistics) / agent_call_log(agent) / sms_record(msg) 三库各落行。
 *
 * @author sentinel-ms
 */
@RestController
@RequestMapping("/api/logistics/notify")
@RequireRole({"ADMIN", "OPERATOR"})
@Validated
public class NotifyController {

    @Autowired
    private LogisticsNotifyService notifyService;

    @Autowired
    private NotificationQueryService queries;

    @GetMapping("/records")
    public BasicResultVO<Map<String, Object>> records(@Valid PageQuery page,
            @RequestParam(required = false) @Size(max = 64) String orderNo,
            @RequestParam(required = false) @Size(max = 16) String channel,
            @RequestParam(required = false) @Size(max = 16) String status) {
        return BasicResultVO.success(queries.records(page, orderNo, channel, status));
    }

    @GetMapping("/records/{id}")
    public ResponseEntity<BasicResultVO<Map<String, Object>>> record(@PathVariable long id) {
        Map<String, Object> record = queries.detail(id);
        if (record == null) return ResponseEntity.status(404).body(BasicResultVO.fail("通知记录不存在"));
        return ResponseEntity.ok(BasicResultVO.success(record));
    }

    @GetMapping("/stats")
    public BasicResultVO<Map<String, Object>> stats() {
        return BasicResultVO.success(queries.stats());
    }

    @PostMapping("/send")
    public ResponseEntity<BasicResultVO<Map<String, Object>>> send(@RequestParam @NotBlank(message = "不能为空")
                                    @Size(max = 64, message = "长度不能超过 64") String orderNo,
                                    @RequestParam(required = false)
                                    @Size(max = 32, message = "长度不能超过 32") String node,
                                    @RequestParam(defaultValue = "buyer")
                                    @Pattern(regexp = "buyer",
                                            message = "当前仅支持买家通知") String role,
                                    @RequestParam(defaultValue = "sms")
                                    @Pattern(regexp = "sms",
                                            message = "当前仅支持短信") String channel) {
        Map<String, Object> order = notifyService.findOrder(orderNo);
        if (order == null) return ResponseEntity.status(404).body(BasicResultVO.fail("订单不存在"));
        String eventNode = node == null || node.trim().isEmpty() ? (String) order.get("current_node") : node.trim();
        if (eventNode == null || eventNode.contains("|")) {
            return ResponseEntity.ok(BasicResultVO.fail("物流节点无效"));
        }
        String language = order.get("buyer_language") == null ? "zh" : order.get("buyer_language").toString();
        if (orderNo.contains("|") || SentinelContext.of(orderNo, eventNode, language, role).toBizId().length() > 64) {
            return ResponseEntity.ok(BasicResultVO.fail("订单号或节点无法生成有效的通知标识"));
        }
        Map<String, Object> row = notifyService.send(order, orderNo, eventNode, role, channel);
        Map<String, Object> resp = new HashMap<>();
        resp.put("orderNo", orderNo);
        resp.put("node", eventNode);
        resp.put("role", role);
        resp.put("channel", channel);
        resp.put("duplicate", row == null);
        if (row != null) {
            resp.put("notificationId", row.get("id"));
            resp.put("traceId", row.get("trace_id"));
            resp.put("status", row.get("status"));
            resp.put("reason", row.get("last_error"));
        }
        return ResponseEntity.ok(BasicResultVO.success(resp));
    }
}
