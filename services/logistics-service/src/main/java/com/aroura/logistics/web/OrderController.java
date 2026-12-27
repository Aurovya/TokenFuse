package com.aroura.logistics.web;

import java.util.Map;
import java.util.List;
import javax.validation.Valid;
import com.aroura.logistics.dto.OrderQuery;
import com.aroura.sentinel.common.vo.BasicResultVO;
import com.aroura.sentinel.web.annotation.RequireRole;
import com.aroura.sentinel.web.vo.CurrentUserVO;
import com.aroura.logistics.service.OrderQueryService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/**
 * 订单查询接口（演示 MERCHANT 行级隔离：各角色只见权限内订单）。
 * 身份由网关注入的 X-User-Name/X-User-Role 经共享 Filter 还原到 request attribute。
 *
 * @author sentinel-ms
 */
@RestController
@RequestMapping("/api/logistics")
@RequireRole({"ADMIN", "OPERATOR", "MERCHANT", "CUSTOMER_SERVICE", "FINANCE"})
@Validated
public class OrderController {

    @Autowired
    private OrderQueryService orderQueryService;

    /**
     * 分页参数必须设界：此前 page=0 会让 OFFSET 变成负数、MySQL 直接报语法错误冒泡成 500；
     * size 无上限则可以一次拉走全表（配合导出的拖库风险）。
     */
    @GetMapping("/orders")
    public BasicResultVO<Map<String, Object>> list(@RequestAttribute("currentUser") CurrentUserVO user,
                                                   @Valid OrderQuery query) {
        return BasicResultVO.success(orderQueryService.list(user, query));
    }

    @GetMapping("/orders/{orderNo}")
    public ResponseEntity<BasicResultVO<Map<String, Object>>> detail(
            @RequestAttribute("currentUser") CurrentUserVO user, @PathVariable String orderNo) {
        return visible(orderQueryService.detail(user, orderNo));
    }

    @GetMapping("/orders/{orderNo}/tracks")
    public ResponseEntity<BasicResultVO<List<Map<String, Object>>>> tracks(
            @RequestAttribute("currentUser") CurrentUserVO user, @PathVariable String orderNo) {
        return visible(orderQueryService.tracks(user, orderNo));
    }

    @GetMapping("/order-options")
    public BasicResultVO<Map<String, Object>> options(@RequestAttribute("currentUser") CurrentUserVO user) {
        return BasicResultVO.success(orderQueryService.options(user));
    }

    private <T> ResponseEntity<BasicResultVO<T>> visible(T value) {
        if (value == null) return ResponseEntity.status(404).body(BasicResultVO.fail("订单不存在"));
        return ResponseEntity.ok(BasicResultVO.success(value));
    }
}
