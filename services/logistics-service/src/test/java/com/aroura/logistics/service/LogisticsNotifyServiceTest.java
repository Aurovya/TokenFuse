package com.aroura.logistics.service;

import java.sql.Timestamp;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import com.aroura.logistics.client.AgentClient;
import com.aroura.logistics.client.AgentGenerateRequest;
import com.aroura.logistics.client.AgentGenerateResponse;
import com.aroura.logistics.web.InternalNotifyController;
import com.aroura.sentinel.logistics.dao.LogisticsDao;
import com.aroura.sentinel.logistics.dao.NotificationDao;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 通知投递与补偿记账测试。
 * <p>
 * 这里盯的是<b>状态语义</b>：SENT / SKIPPED / FAILED 三者不能混。
 * 尤其是「没有接收方」必须落成 SKIPPED —— 若留在 PENDING，补偿任务会把它当成
 * 崩溃遗留的记录反复重投。
 */
@ExtendWith(MockitoExtension.class)
class LogisticsNotifyServiceTest {

    private static final String ORDER_NO = "OMT-TEST-0001";
    private static final long ROW_ID = 100L;
    private static final String TRACE_ID = ORDER_NO + "|IN_TRANSIT|zh|buyer";

    @Mock
    private NotificationDao notificationDao;
    @Mock
    private LogisticsDao logisticsDao;
    @Mock
    private AgentClient agentClient;
    @Mock
    private NotificationSender sender;

    @InjectMocks
    private LogisticsNotifyService notifyService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(notifyService, "dispatchEnabled", true);
        ReflectionTestUtils.setField(notifyService, "dispatchTemplateId", 3L);
        ReflectionTestUtils.setField(notifyService, "dedupHours", 24);
        ReflectionTestUtils.setField(notifyService, "maxAttempts", 5);
        ReflectionTestUtils.setField(notifyService, "baseBackoffSeconds", 30L);
    }

    /** agent 正常返回时只用到 data.content。 */
    private static AgentGenerateResponse agentResp(String content) {
        AgentGenerateResponse resp = new AgentGenerateResponse();
        AgentGenerateResponse.Payload data = new AgentGenerateResponse.Payload();
        data.setContent(content);
        resp.setData(data);
        return resp;
    }

    /** 订单存在且带合法手机号。 */
    private void givenOrderWithPhone(String phone) {
        Map<String, Object> order = new HashMap<>(4);
        order.put("buyer_phone", phone);
        order.put("buyer_id", "王芳");
        order.put("buyer_language", "zh");
        when(logisticsDao.findOrderByNo(ORDER_NO)).thenReturn(order);
        when(agentClient.generate(any(AgentGenerateRequest.class)))
                .thenReturn(agentResp("您的订单已更新"));
        when(notificationDao.insert(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), eq("PENDING"), eq(TRACE_ID), startsWith(TRACE_ID + "|"))).thenReturn(ROW_ID);
    }

    @Test
    void 投递成功应标记SENT() {
        givenOrderWithPhone("13800000001");
        when(sender.submit(anyString(), eq(ORDER_NO), eq("13800000001"), eq(3L))).thenReturn(true);
        when(notificationDao.queryById(ROW_ID)).thenReturn(row(0));

        notifyService.send(ORDER_NO, "IN_TRANSIT", "buyer", "sms");

        ArgumentCaptor<String> attempt = ArgumentCaptor.forClass(String.class);
        verify(notificationDao).insert(eq(ORDER_NO), eq("IN_TRANSIT"), eq("buyer"), eq("sms"),
                anyString(), eq("zh"), eq("PENDING"), eq(TRACE_ID), attempt.capture());
        verify(sender).submit(attempt.getValue(), ORDER_NO, "13800000001", 3L);
        verify(notificationDao).markSent(ROW_ID, attempt.getValue());
        verify(notificationDao, never()).markFailed(anyLong(), any(), any(), any());
        verify(notificationDao, never()).markSkipped(anyLong(), anyString(), anyString());
    }

    /** 失败要带上退避时间，否则补偿任务无从判断何时该重投。 */
    @Test
    void 投递失败应记录原因并安排退避() {
        givenOrderWithPhone("13800000001");
        when(sender.submit(anyString(), anyString(), anyString(), anyLong())).thenReturn(false);
        when(notificationDao.queryById(ROW_ID)).thenReturn(row(0));

        notifyService.send(ORDER_NO, "IN_TRANSIT", "buyer", "sms");

        ArgumentCaptor<Timestamp> next = ArgumentCaptor.forClass(Timestamp.class);
        verify(notificationDao).markFailed(eq(ROW_ID), anyString(), anyString(), next.capture());
        assertNotNull(next.getValue(), "首次失败应安排下一次重试时间");
        assertTrue(next.getValue().getTime() > System.currentTimeMillis(), "重试时间应在未来");
    }

    /** 到达上限后必须停止，否则一条坏消息会被永远重投。 */
    @Test
    void 达到重试上限应停止补偿() {
        Map<String, Object> last = failedRow(4);
        when(notificationDao.claimForRetry(eq(ROW_ID), anyString(), eq(4), eq(5), eq(60))).thenReturn(true);
        when(logisticsDao.findOrderByNo(ORDER_NO)).thenReturn(Collections.singletonMap("buyer_phone", "13800000001"));
        when(sender.submit(anyString(), anyString(), anyString(), anyLong())).thenThrow(new IllegalStateException("timeout"));
        notifyService.retryOne(last, 60);

        ArgumentCaptor<Timestamp> next = ArgumentCaptor.forClass(Timestamp.class);
        verify(notificationDao).markFailed(eq(ROW_ID), anyString(), anyString(), next.capture());
        assertNull(next.getValue(), "达到上限应清空重试时间，退出补偿循环");
    }

    /** 没有接收方是「本就不该发」，必须是 SKIPPED —— 留在 PENDING 会被补偿任务反复重投。 */
    @Test
    void 无接收方应标记SKIPPED而不是留PENDING() {
        Map<String, Object> order = new HashMap<>(2);
        order.put("buyer_phone", "");
        order.put("buyer_id", "买家姓名");
        when(logisticsDao.findOrderByNo(ORDER_NO)).thenReturn(order);
        when(agentClient.generate(any(AgentGenerateRequest.class))).thenReturn(agentResp("文案"));
        when(notificationDao.insert(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(ROW_ID);

        when(notificationDao.queryById(ROW_ID)).thenReturn(row(0));
        notifyService.send(ORDER_NO, "IN_TRANSIT", "buyer", "sms");

        verify(notificationDao).markSkipped(eq(ROW_ID), anyString(), anyString());
        verify(sender, never()).submit(anyString(), anyString(), anyString(), anyLong());
    }

    /** 去重命中时不应再落一行 —— 否则每次调用都会新增记录。 */
    @Test
    void 去重命中应直接跳过() {
        when(notificationDao.existsRecent(ORDER_NO, "IN_TRANSIT", "buyer", 24)).thenReturn(true);

        assertNull(notifyService.send(ORDER_NO, "IN_TRANSIT", "buyer", "sms"));
        verify(notificationDao, never()).insert(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), anyString());
    }

    /** 补偿重投走同一条投递路径；接收方按订单现况重新推导。 */
    @Test
    void 补偿重投应重新解析接收方() {
        Map<String, Object> order = new HashMap<>(2);
        order.put("buyer_phone", "13900000002");
        order.put("buyer_id", "李四");
        when(logisticsDao.findOrderByNo(ORDER_NO)).thenReturn(order);
        when(notificationDao.claimForRetry(eq(ROW_ID), anyString(), eq(1), eq(5), eq(60))).thenReturn(true);
        when(sender.submit(anyString(), anyString(), anyString(), anyLong())).thenReturn(true);

        assertTrue(notifyService.retryOne(failedRow(1), 60));
        ArgumentCaptor<String> attempt = ArgumentCaptor.forClass(String.class);
        verify(notificationDao).claimForRetry(eq(ROW_ID), attempt.capture(), eq(1), eq(5), eq(60));
        assertTrue(attempt.getValue().startsWith(TRACE_ID + "|"));
        verify(sender).submit(attempt.getValue(), ORDER_NO, "13900000002", 3L);
        verify(notificationDao).markSent(ROW_ID, attempt.getValue());
    }

    @Test
    void 重试保留业务标识并替换投递标识() {
        Map<String, Object> failed = failedRow(1);
        failed.put("trace_id", "original");
        failed.put("dispatch_id", "original|old");
        when(notificationDao.claimForRetry(eq(ROW_ID), startsWith("original|"), eq(1), eq(5), eq(60))).thenReturn(true);
        when(logisticsDao.findOrderByNo(ORDER_NO)).thenReturn(Collections.singletonMap("buyer_phone", "13800000001"));
        assertTrue(notifyService.retryOne(failed, 60));
        ArgumentCaptor<String> attempt = ArgumentCaptor.forClass(String.class);
        verify(sender).submit(attempt.capture(), eq(ORDER_NO), eq("13800000001"), eq(3L));
        assertTrue(attempt.getValue().startsWith("original|"));
        assertFalse(attempt.getValue().equals(failed.get("dispatch_id")));
        verify(notificationDao).markFailed(eq(ROW_ID), eq(attempt.getValue()), anyString(), any(Timestamp.class));
    }

    @Test
    void 未认领的重试不得发送() {
        assertFalse(notifyService.retryOne(failedRow(1), 60));
        verify(sender, never()).submit(anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void 提前收到受理回执可直接确认() {
        Map<String, Object> pending = row(0);
        pending.put("status", "PENDING");
        pending.put("dispatch_id", TRACE_ID + "|current");
        when(notificationDao.findForReceipt(TRACE_ID + "|current")).thenReturn(pending);
        notifyService.applyReceipt(TRACE_ID + "|current", true, null);
        verify(notificationDao).markDispatched(ROW_ID, TRACE_ID + "|current");
    }

    @Test
    void 已确认或无法匹配的拒收回执不安排重试() {
        Map<String, Object> confirmed = row(0);
        confirmed.put("status", "DISPATCHED");
        when(notificationDao.findForReceipt(TRACE_ID + "|current")).thenReturn(confirmed);
        notifyService.applyReceipt(TRACE_ID + "|current", false, "duplicate");
        notifyService.applyReceipt(TRACE_ID + "|old", false, "stale");
        verify(notificationDao, never()).markFailed(anyLong(), any(), any(), any());
    }

    @Test
    void 没有明确结果的回执不作为拒收处理() {
        InternalNotifyController controller = new InternalNotifyController();
        ReflectionTestUtils.setField(controller, "notifyService", notifyService);
        Map<String, Object> input = new HashMap<>();
        input.put("bizId", TRACE_ID);
        assertEquals("A0001", controller.receipt(input).get("status"));
        input.put("accepted", "unknown");
        assertEquals("A0001", controller.receipt(input).get("status"));
        verify(notificationDao, never()).findForReceipt(anyString());
    }

    @Test
    void 历史回执按空投递标识更新() {
        Map<String, Object> sent = row(0);
        sent.put("status", "SENT");
        sent.put("order_no", ORDER_NO);
        when(notificationDao.findForReceipt(TRACE_ID)).thenReturn(sent);
        notifyService.applyReceipt(TRACE_ID, false, "rejected");
        verify(notificationDao).markFailed(eq(ROW_ID), isNull(), eq("rejected"), any(Timestamp.class));
    }

    private Map<String, Object> failedRow(int retryCount) {
        Map<String, Object> failed = row(retryCount);
        failed.put("order_no", ORDER_NO);
        failed.put("node", "IN_TRANSIT");
        failed.put("role", "buyer");
        failed.put("language", "zh");
        return failed;
    }

    private Map<String, Object> row(int retryCount) {
        Map<String, Object> row = new HashMap<>(4);
        row.put("id", ROW_ID);
        row.put("retry_count", retryCount);
        return row;
    }
}
