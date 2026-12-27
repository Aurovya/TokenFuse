package com.aroura.sentinel.web.controller.auth;

import com.aroura.sentinel.common.vo.BasicResultVO;
import com.aroura.sentinel.web.annotation.RequireRole;
import com.aroura.sentinel.web.vo.CurrentUserVO;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequireRole({"ADMIN", "OPERATOR", "MERCHANT", "CUSTOMER_SERVICE", "FINANCE"})
public class PermissionController {
    @GetMapping("/api/auth/permissions/me")
    public BasicResultVO<Map<String, Object>> permissions(@RequestAttribute("currentUser") CurrentUserVO user) {
        String role = user.getRole();
        List<String> paths = new ArrayList<>();
        List<String> actions = new ArrayList<>();
        if (Arrays.asList("ADMIN", "OPERATOR", "MERCHANT", "CUSTOMER_SERVICE", "FINANCE").contains(role)) {
            paths.add("/tms/order");
            paths.add("/logistics/track");
            actions.add("order:read");
            actions.add("track:read");
        }
        if (Arrays.asList("ADMIN", "OPERATOR", "FINANCE").contains(role)) {
            paths.add("/dashboard");
            actions.add("dashboard:read");
        }
        if ("ADMIN".equals(role) || "OPERATOR".equals(role)) {
            paths.add("/notification/list");
            actions.add("notification:read");
            actions.add("notification:send");
        }
        Map<String, Object> result = new HashMap<>();
        result.put("role", role);
        result.put("paths", paths);
        result.put("permissions", actions);
        return BasicResultVO.success(result);
    }
}
