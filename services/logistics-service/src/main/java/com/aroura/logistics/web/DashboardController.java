package com.aroura.logistics.web;

import com.aroura.logistics.service.DashboardQueryService;
import com.aroura.sentinel.common.vo.BasicResultVO;
import com.aroura.sentinel.web.annotation.RequireRole;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/logistics/dashboard")
@RequireRole({"ADMIN", "OPERATOR", "FINANCE"})
public class DashboardController {
    private final DashboardQueryService service;

    public DashboardController(DashboardQueryService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public BasicResultVO<Map<String, Object>> overview() {
        return BasicResultVO.success(service.overview());
    }

    @GetMapping("/order-trend")
    public BasicResultVO<List<Map<String, Object>>> trend(@RequestParam(defaultValue = "7") int days) {
        if (days != 7 && days != 14 && days != 30) return BasicResultVO.fail("仅支持 7、14、30 天");
        return BasicResultVO.success(service.trend(days));
    }

    @GetMapping("/channel-mix")
    public BasicResultVO<List<Map<String, Object>>> channels() {
        return BasicResultVO.success(service.channels());
    }

    @GetMapping("/carrier-volume")
    public BasicResultVO<List<Map<String, Object>>> carriers() {
        return BasicResultVO.success(service.carriers());
    }
}
