package dev.tokenfuse;

import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
@RequestMapping("/api")
public class Access implements WebMvcConfigurer, HandlerInterceptor {
    public record User(String name, String role, boolean sandbox) {
        public boolean admin() { return role.equals("ADMIN"); }
        public void require(boolean allowed) {
            if (!allowed) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        public void owns(Object owner) {
            require(admin() || name.equals(owner));
        }
    }
    public record Login(String name, String password) {}
    private final Map<String,String> credentials;
    private final boolean sandbox;

    public Access(@Value("${ADMIN_PASSWORD}") String admin, @Value("${SALES_PASSWORD}") String sales,
                  @Value("${CARE_PASSWORD}") String care, @Value("${VIEW_PASSWORD}") String viewer,
                  @Value("${SANDBOX:false}") boolean sandbox) {
        credentials = Map.of("admin",admin,"sales",sales,"care",care,"viewer",viewer);
        if (credentials.values().stream().anyMatch(s -> s.isBlank() || s.length() < 12))
            throw new IllegalArgumentException("Account passwords must have 12 or more characters");
        this.sandbox = sandbox;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        response.setHeader("Cache-Control","no-store");
        boolean read = request.getMethod().equals("GET");
        if (!read && !"1".equals(request.getHeader("X-TokenFuse-Console")))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (request.getRequestURI().equals("/api/login")) return true;
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute("user") instanceof User user))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        user.require(read || !user.role().equals("VIEWER") || request.getRequestURI().equals("/api/logout"));
        return true;
    }

    @PostMapping("/login")
    User login(@RequestBody Login login, HttpServletRequest request) {
        String expected = credentials.getOrDefault(Objects.toString(login.name(), ""), "");
        if (expected.isEmpty() || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                Objects.toString(login.password(), "").getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (request.getSession(false) != null) request.getSession().invalidate();
        User user = new User(login.name(), switch (login.name()) {
            case "admin" -> "ADMIN";
            case "viewer" -> "VIEWER";
            default -> "OPERATOR";
        }, sandbox);
        request.getSession(true).setAttribute("user", user);
        return user;
    }

    @GetMapping("/me")
    User me(@SessionAttribute User user) { return user; }

    @PostMapping("/logout")
    void logout(HttpSession session) { session.invalidate(); }
}
