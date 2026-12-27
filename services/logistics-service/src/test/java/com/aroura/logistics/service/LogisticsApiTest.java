package com.aroura.logistics.service;

import com.aroura.logistics.web.DashboardController;
import com.aroura.logistics.web.NotifyController;
import com.aroura.logistics.web.OrderController;
import com.aroura.sentinel.ms.web.GlobalExceptionHandler;
import com.aroura.sentinel.ms.web.RoleCheckInterceptor;
import com.aroura.sentinel.web.vo.CurrentUserVO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LogisticsApiTest {
    private final CurrentUserVO user = new CurrentUserVO();
    private final List<String> queries = new ArrayList<>();
    private final LogisticsNotifyService sending = mock(LogisticsNotifyService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        user.setRole("MERCHANT");
        user.setUsername("merchant-a");
        JdbcTemplate db = new JdbcTemplate() {
            @Override
            public Map<String, Object> queryForMap(String sql) {
                queries.add(sql);
                return Collections.singletonMap("totalOrders", 2);
            }
            @Override
            public List<Map<String, Object>> queryForList(String sql) {
                return queryForList(sql, new Object[0]);
            }
            @Override
            public <T> T queryForObject(String sql, Class<T> type, Object... args) {
                queries.add(sql);
                return type.cast(0L);
            }
            @Override
            public List<Map<String, Object>> queryForList(String sql, Object... args) {
                queries.add(sql);
                return Collections.emptyList();
            }
        };
        RoleCheckInterceptor roles = new RoleCheckInterceptor();
        ReflectionTestUtils.setField(roles, "enabled", true);
        OrderController orders = new OrderController();
        ReflectionTestUtils.setField(orders, "orderQueryService", new OrderQueryService(db));
        NotifyController notifications = new NotifyController();
        ReflectionTestUtils.setField(notifications, "queries", new NotificationQueryService(db));
        ReflectionTestUtils.setField(notifications, "notifyService", sending);
        mvc = MockMvcBuilders.standaloneSetup(orders, notifications, new DashboardController(new DashboardQueryService(db)))
                .addInterceptors(roles).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private JsonNode read(String path) throws Exception {
        byte[] response = mvc.perform(get("/api/logistics" + path).requestAttr("currentUser", user))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        return new ObjectMapper().readTree(response);
    }

    @Test
    void paginationAcceptsLegacySizeAndPrefersPerPage() throws Exception {
        assertEquals(5, read("/orders?size=5").at("/data/perPage").asInt());
        JsonNode result = read("/orders?page=2&size=5&perPage=10&node=ANOMALY&merchantId=9");
        assertEquals("0", result.path("status").asText());
        assertEquals(10, result.at("/data/perPage").asInt());
        assertEquals(2, result.at("/data/page").asInt());
        assertTrue(result.at("/data/rows").isArray());
        assertTrue(queries.get(3).contains("o.merchant_id = ?"));
        assertTrue(queries.get(3).contains("DELIVERY_FAILED"));
        assertTrue(queries.stream().allMatch(sql -> sql.contains("owner_username=?")));
    }

    @Test
    void invalidPagesAndDatesNeverQueryDatabase() throws Exception {
        for (String params : new String[]{"page=0", "perPage=201", "startDate=2026-12-10&endDate=2026-12-01"}) {
            assertNotEquals("0", read("/orders?" + params).path("status").asText());
        }
        assertTrue(queries.isEmpty());
    }

    @Test
    void merchantScopeAppliesToDetailsTracksAndOptions() throws Exception {
        for (String path : new String[]{"/orders/absent", "/orders/absent/tracks"}) {
            mvc.perform(get("/api/logistics" + path).requestAttr("currentUser", user)).andExpect(status().isNotFound());
        }
        assertTrue(read("/order-options").at("/data/nodes").size() > 0);
        assertEquals(4, queries.size());
        assertTrue(queries.stream().allMatch(sql -> sql.contains("owner_username=?")));
        user.setUsername("");
        read("/orders");
        assertTrue(queries.get(4).contains("1=0"));
    }

    @Test
    void merchantCannotAccessNotificationsOrDashboard() throws Exception {
        for (String path : new String[]{"/notify/records", "/notify/stats", "/dashboard/overview"}) {
            mvc.perform(get("/api/logistics" + path).requestAttr("currentUser", user)).andExpect(status().isForbidden());
        }
        mvc.perform(post("/api/logistics/notify/send").requestAttr("currentUser", user)
                .param("orderNo", "ORD-1")).andExpect(status().isForbidden());
        verifyNoInteractions(sending);
    }

    @Test
    void sendUsesOrderNodeAndReportsDuplicate() throws Exception {
        user.setRole("OPERATOR");
        Map<String, Object> order = Collections.singletonMap("current_node", "DELIVERED");
        when(sending.findOrder("ORD-1")).thenReturn(order);
        when(sending.send(order, "ORD-1", "DELIVERED", "buyer", "sms")).thenReturn(null);
        byte[] response = mvc.perform(post("/api/logistics/notify/send").requestAttr("currentUser", user)
                .param("orderNo", "ORD-1")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        verify(sending).send(order, "ORD-1", "DELIVERED", "buyer", "sms");
        assertTrue(new ObjectMapper().readTree(response).at("/data/duplicate").asBoolean());
    }

    @Test
    void financeReadsDashboardButNotNotifications() throws Exception {
        user.setRole("FINANCE");
        assertEquals(2, read("/dashboard/overview").at("/data/totalOrders").asInt());
        for (String path : new String[]{"channel-mix", "carrier-volume", "order-trend?days=14"}) {
            assertTrue(read("/dashboard/" + path).path("data").isArray());
        }
        assertNotEquals("0", read("/dashboard/order-trend?days=365").path("status").asText());
        mvc.perform(get("/api/logistics/notify/records").requestAttr("currentUser", user))
                .andExpect(status().isForbidden());
    }

    @Test
    void successfulNotificationReturnsReferenceAndStatus() throws Exception {
        user.setRole("ADMIN");
        Map<String, Object> order = Collections.singletonMap("current_node", "DELIVERED");
        Map<String, Object> record = new java.util.HashMap<>();
        record.put("id", 38L);
        record.put("status", "SENT");
        when(sending.findOrder("ORD-2")).thenReturn(order);
        when(sending.send(order, "ORD-2", "DELIVERED", "buyer", "sms")).thenReturn(record);
        byte[] response = mvc.perform(post("/api/logistics/notify/send").requestAttr("currentUser", user)
                .param("orderNo", "ORD-2")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        JsonNode data = new ObjectMapper().readTree(response).path("data");
        assertEquals(38L, data.path("notificationId").asLong());
        assertEquals("SENT", data.path("status").asText());
        assertFalse(data.path("duplicate").asBoolean());
    }

    @Test
    void notificationFilteringAndMissingRecord() throws Exception {
        user.setRole("ADMIN");
        JsonNode result = read("/notify/records?status=DISPATCHED&startDate=2026-01-01&perPage=15");
        assertEquals(15, result.at("/data/perPage").asInt());
        assertTrue(queries.get(1).contains("n.status = ?"));
        assertTrue(queries.get(1).contains("n.created_at >= ?"));
        mvc.perform(get("/api/logistics/notify/records/123").requestAttr("currentUser", user))
                .andExpect(status().isNotFound());
    }
}
