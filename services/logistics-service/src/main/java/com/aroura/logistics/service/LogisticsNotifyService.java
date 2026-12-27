package com.aroura.logistics.service;

import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;

import com.aroura.sentinel.logistics.context.SentinelContext;
import com.aroura.sentinel.logistics.dao.LogisticsDao;
import com.aroura.sentinel.logistics.dao.NotificationDao;
import com.aroura.logistics.client.AgentClient;
import com.aroura.logistics.client.AgentGenerateRequest;
import com.aroura.logistics.client.AgentGenerateResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Service;

/**
 * 通知闭环编排（logistics-service 侧）。
 * <p>
 * 由单体 SentinelNotifyService 拆分而来：
 * - 「Agent 生成文案」内联调用 → AgentClient(REST agent-service)；
 * - 「sendService.send 分发」内联调用 → NotificationSender。
 * 本进程只负责：去重 → 取订单买家上下文 → 生成文案 → 落 notification_record(PENDING)
 * → 投递 msg → 回写状态。traceId 沿用 SentinelContext(orderNo|node|lang|role)，
 * 每次投递另生成独立标识，用于匹配渠道回执。
 * <p>
 * 状态语义（补偿任务依赖它区分「该重投」与「本就不该发」）：
 * SENT     投递已被 msg-service 受理
 * PENDING  刚落库、投递尚未完成；只应短暂存在
 * SKIPPED  没有可用接收方或投递未启用 —— 终态，不重投
 * FAILED   投递失败，由 NotificationRetryTask 按退避重投，超过上限后停在此状态
 *
 * @author sentinel-ms
 */
// 配置热刷新：本类持有 notify.dedup-hours / notify.dispatch.* / notify.retry.max-attempts
// 与 base-backoff-seconds —— 它们是 Nacos README 所列"可热调业务 knob"的主力。
// @RefreshScope 产生 CGLIB 作用域代理（本类无接口），@Autowired 接线无需改动。
// 与 NotificationRetryTask 同批刷新，投递与补偿两侧的阈值才不会出现"一半新一半旧"的窗口。
@Service
@RefreshScope
public class LogisticsNotifyService {

    private static final Logger log = LoggerFactory.getLogger(LogisticsNotifyService.class);

    @Autowired
    private NotificationDao notificationDao;
    @Autowired
    private LogisticsDao logisticsDao;
    @Autowired
    private AgentClient agentClient;
    @Autowired
    private NotificationSender sender;

    @Value("${notify.dispatch.enabled:true}")
    private boolean dispatchEnabled;
    @Value("${notify.dispatch.template-id:3}")
    private long dispatchTemplateId;
    @Value("${notify.dedup-hours:24}")
    private int dedupHours;

    /** 投递失败后的最大重试次数（含首次失败），达到后不再重投。 */
    @Value("${notify.retry.max-attempts:5}")
    private int maxAttempts;
    /** 退避基数（秒），实际等待为 base * 2^(已重试次数)。 */
    @Value("${notify.retry.base-backoff-seconds:30}")
    private long baseBackoffSeconds;

    public Map<String, Object> findOrder(String orderNo) {
        return logisticsDao.findOrderByNo(orderNo);
    }

    public Map<String, Object> send(String orderNo, String node, String role, String channel) {
        return send(findOrder(orderNo), orderNo, node, role, channel);
    }

    public Map<String, Object> send(Map<String, Object> order, String orderNo, String node, String role, String channel) {
        // 同一订单+节点+角色 在去重窗内已通知则跳过（FAILED/SKIPPED 不计入，见 NotificationDao#existsRecent）
        if (notificationDao.existsRecent(orderNo, node, role, dedupHours)) {
            log.info("[Notify] {}-小时内已通知，跳过 orderNo={} node={} role={}", dedupHours, orderNo, node, role);
            return null;
        }

        String language = "zh";
        String productInfo = "商品信息";
        if (order != null) {
            if (order.get("buyer_language") != null) {
                language = String.valueOf(order.get("buyer_language"));
            }
            productInfo = buildProductInfo(order);
        }
        String buyerId = resolveRecipient(order);

        SentinelContext ctx = SentinelContext.of(orderNo, node, language, role);
        String traceId = ctx.toBizId();

        String content = generateContent(orderNo, node, language, productInfo, traceId);
        if (content == null || content.trim().isEmpty()) {
            content = "您的订单 " + orderNo + " 物流状态已更新为：" + node;
        }

        // 直接取自增主键定位本条记录。原实现改为回查「同 order_no 的最新一行」，
        // 那是前导通配符全表扫，并发下还可能拿到别人的行、把状态改到错误对象上。
        String dispatchId = newDispatchId(traceId);
        long id = notificationDao.insert(orderNo, node, role, channel, content, language, "PENDING", traceId, dispatchId);
        if (id <= 0) throw new IllegalStateException("通知记录创建失败");
        dispatch(id, dispatchId, 0, buyerId, orderNo);
        Map<String, Object> row = notificationDao.queryById(id);
        if (row == null) throw new IllegalStateException("通知记录查询失败");
        return row;
    }

    /**
     * 应用投递回执（msg-service 把渠道的真实结果回传后调用）。
     * <p>
     * 补上「SENT 不等于已送达」这最后一环：SENT 只说明 msg-service 受理了，
     * 渠道仍可能直接拒收（余额不足、模板未报备、号码非法）。
     * <ul>
     *   <li>受理 → DISPATCHED：这是一个比 SENT 更强的结论，但仍不等于用户已收到
     *       （后者依赖运营商回执，那条链路尚未接入）。</li>
     *   <li>拒收 → 走既有补偿路径重投，与投递失败同等对待。</li>
     * </ul>
     * 回执可能重复或乱序到达，故状态迁移都带前置条件，重复应用是安全的。
     */
    public void applyReceipt(String bizId, boolean accepted, String detail) {
        if (bizId == null || bizId.trim().isEmpty()) {
            return;
        }
        Map<String, Object> row = notificationDao.findForReceipt(bizId);
        if (row == null) {
            log.warn("[NotifyReceipt] 无法唯一匹配通知记录，忽略 bizId={}", bizId);
            return;
        }
        if (!"PENDING".equals(row.get("status")) && !"SENT".equals(row.get("status"))) {
            return;
        }
        long id = ((Number) row.get("id")).longValue();
        String dispatchId = (String) row.get("dispatch_id");
        if (accepted) {
            int affected = notificationDao.markDispatched(id, dispatchId);
            log.info("[NotifyReceipt] id={} 渠道已受理 → DISPATCHED（影响 {} 行）", id, affected);
        } else {
            scheduleRetry(id, dispatchId, ((Number) row.get("retry_count")).intValue(), String.valueOf(row.get("order_no")),
                    detail == null || detail.isEmpty() ? "渠道拒绝受理" : detail);
        }
    }

    /**
     * 补偿入口：对一条已存在的通知记录重新投递。
     * <p>
     * 接收方按订单号重新推导 —— 首次失败可能是因为订单当时还没有可用手机号，
     * 之后补全了就该能发出去。
     */
    public boolean retryOne(Map<String, Object> row, int leaseSeconds) {
        long id = ((Number) row.get("id")).longValue();
        String orderNo = String.valueOf(row.get("order_no"));
        String traceId = (String) row.get("trace_id");
        if (traceId == null || traceId.isEmpty()) {
            traceId = SentinelContext.of(orderNo, (String) row.get("node"),
                    (String) row.get("language"), (String) row.get("role")).toBizId();
        }
        String dispatchId = newDispatchId(traceId);
        int attempts = ((Number) row.get("retry_count")).intValue();
        if (!notificationDao.claimForRetry(id, dispatchId, attempts, maxAttempts, leaseSeconds)) {
            return false;
        }
        dispatch(id, dispatchId, attempts, resolveRecipient(logisticsDao.findOrderByNo(orderNo)), orderNo);
        return true;
    }

    private String newDispatchId(String traceId) {
        return traceId + "|" + UUID.randomUUID();
    }

    private String resolveRecipient(Map<String, Object> order) {
        if (order == null) {
            return null;
        }
        String bp = order.get("buyer_phone") == null ? "" : String.valueOf(order.get("buyer_phone")).trim();
        if (bp.matches("\\d{6,15}")) {
            return bp;
        }
        return null;
    }

    /**
     * 调 agent-service 生成通知文案。
     * <p>
     * 失败一律降级为空串（由 {@link #send} 兜底成默认文案）：AI 文案是增强项，
     * 拿不到不该让买家的物流通知整个断掉。降级策略放在编排层而非客户端 ——
     * 客户端只是传输契约，重试/降级由这里和 NotificationRetryTask 统一负责。
     */
    private String generateContent(String orderNo, String node, String language, String productInfo, String traceId) {
        try {
            AgentGenerateResponse resp = agentClient.generate(
                    new AgentGenerateRequest(orderNo, node, language, productInfo, traceId));
            if (resp == null || resp.getData() == null) {
                return "";
            }
            String content = resp.getData().getContent();
            return content == null ? "" : content;
        } catch (Exception e) {
            log.warn("[Notify] 生成文案失败，降级默认 orderNo={} node={} err={}", orderNo, node, e.getMessage());
            return "";
        }
    }

    private String buildProductInfo(Map<String, Object> order) {
        String dest = order.get("destination_country") == null ? "" : String.valueOf(order.get("destination_country"));
        String merchant = order.get("merchant_name") == null ? "" : String.valueOf(order.get("merchant_name"));
        if (dest.isEmpty() && merchant.isEmpty()) {
            return "商品信息";
        }
        return "目的地:" + dest + ",商家:" + merchant;
    }

    /**
     * 投递到 msg-service 并回写状态。
     * <p>
     * 「本就不该发」必须显式落成 SKIPPED，不能留在 PENDING ——
     * 否则补偿任务无法区分它和「落库后进程崩了」，会把无接收方的记录反复重投。
     * <p>
     * <b>本类（及其调用的两个 Feign 客户端）刻意不启用熔断</b>：下面的 {@code catch (Exception)}
     * 会把包括断路器 {@code CallNotPermittedException} 在内的一切失败都收敛成
     * {@link #scheduleRetry}。那等于在**从未真正探测下游**的情况下消耗一次重试额度，
     * 把本可恢复的通知推成终态 FAILED —— 与熔断的本意相反。
     * 失败计数/退避/终态统一由本状态机 + {@code NotificationRetryTask} 负责，
     * 这是这一层正确的唯一韧性机制。详见本服务 application.yml 的 feign 块。
     */
    private void dispatch(long id, String dispatchId, int attempts, String buyerId, String orderNo) {
        if (id <= 0) {
            return;
        }
        if (!dispatchEnabled) {
            notificationDao.markSkipped(id, dispatchId, "notify.dispatch.enabled=false");
            return;
        }
        if (dispatchTemplateId <= 0) {
            notificationDao.markSkipped(id, dispatchId, "notify.dispatch.template-id 未配置");
            return;
        }
        if (buyerId == null || buyerId.isEmpty() || "null".equals(buyerId)) {
            notificationDao.markSkipped(id, dispatchId, "订单无有效买家手机号");
            return;
        }
        boolean accepted;
        try {
            accepted = sender.submit(dispatchId, orderNo, buyerId, dispatchTemplateId);
        } catch (Exception e) {
            log.error("[NotifyDispatch] 失败 id={} orderNo={}", id, orderNo, e);
            scheduleRetry(id, dispatchId, attempts, orderNo, e.getMessage());
            return;
        }
        if (!accepted) {
            scheduleRetry(id, dispatchId, attempts, orderNo, "msg-service 拒绝受理（send 未返回成功）");
        } else if (notificationDao.markSent(id, dispatchId) == 1) {
            log.info("[NotifyDispatch] id={} orderNo={} submitStatus=SENT", id, orderNo);
        }
    }

    /** 登记失败并按指数退避安排下一次重试；超过上限则停在 FAILED 等人工介入。 */
    private void scheduleRetry(long id, String dispatchId, int attempts, String orderNo, String error) {
        if (attempts + 1 >= maxAttempts) {
            // nextRetryAt 传 null：补偿任务只捞 next_retry_at 非空的记录，这里即退出补偿循环
            if (notificationDao.markFailed(id, dispatchId, error + "（已达重试上限 " + maxAttempts + " 次，停止自动补偿）", null) == 1) {
                log.warn("[NotifyDispatch] id={} orderNo={} 重试已达上限 {} 次，停止补偿", id, orderNo, maxAttempts);
            }
            return;
        }
        // 退避：base * 2^attempts，上限 2^10 倍避免溢出
        long backoffSeconds = baseBackoffSeconds * (1L << Math.min(attempts, 10));
        Timestamp nextRetryAt = new Timestamp(System.currentTimeMillis() + backoffSeconds * 1000L);
        if (notificationDao.markFailed(id, dispatchId, error, nextRetryAt) == 1) {
            log.warn("[NotifyDispatch] id={} orderNo={} 第 {} 次失败，{}s 后重试", id, orderNo, attempts + 1, backoffSeconds);
        }
    }
}
