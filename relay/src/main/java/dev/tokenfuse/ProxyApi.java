package dev.tokenfuse;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

@RestController
public class ProxyApi {
    private static final int MAX_BODY = 1024 * 1024;
    private final Ledger ledger;
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private final int timeout;

    public ProxyApi(Ledger ledger, ObjectMapper json, @Value("${RELAY_TIMEOUT_MS:30000}") int timeout) {
        if (timeout < 100 || timeout > 60000) throw new IllegalArgumentException("Invalid timeout");
        this.ledger = ledger;
        this.json = json;
        this.timeout = timeout;
    }

    @PreDestroy
    void close() {
        deadlines.shutdownNow();
    }

    @PostMapping(value="/v1/chat/completions", consumes="application/json")
    void chat(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String bearer = request.getHeader("Authorization");
        if (bearer == null || !bearer.startsWith("Bearer ")) {
            error(response, 401, "Missing key");
            return;
        }
        String visitor = request.getHeader("X-End-User-Id");
        String clientId = Optional.ofNullable(request.getHeader("Idempotency-Key")).orElseGet(() -> UUID.randomUUID().toString());
        if (visitor == null || !visitor.matches("[a-zA-Z0-9_.:-]{1,96}") || !clientId.matches("[a-zA-Z0-9_.:-]{1,80}")) {
            error(response, 400, "Invalid visitor or request identifier");
            return;
        }
        byte[] bytes = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) {
            error(response, 413, "Request too large");
            return;
        }
        JsonNode root;
        try {
            root = json.readTree(bytes);
        } catch (IOException ex) {
            error(response, 400, "Invalid JSON");
            return;
        }
        if (!(root instanceof ObjectNode body) || !body.path("messages").isArray() || body.path("messages").isEmpty()
                || (body.has("stream") && !body.get("stream").isBoolean())
                || (body.has("max_tokens") && !body.get("max_tokens").isInt())) {
            error(response, 400, "Expected chat messages");
            return;
        }
        int max = body.path("max_tokens").asInt(500);
        if (max < 1 || max > 8192 || body.has("n") || body.has("max_completion_tokens")) {
            error(response, 400, "Only one completion with 1-8192 tokens supported");
            return;
        }
        Ledger.Ticket ticket;
        try {
            ticket = ledger.start(bearer.substring(7), visitor, clientId, bytes.length, max);
        } catch (Ledger.Rejected ex) {
            error(response, ex.code, ex.getMessage());
            return;
        }
        response.setHeader("X-Request-Id", ticket.id());
        if (ticket.block() != null) {
            error(response, 429, ticket.block());
            return;
        }
        boolean stream = body.path("stream").asBoolean();
        Observation observed = new Observation(json);
        String fault = "UPSTREAM";
        try {
            response.setHeader("X-TokenFuse-Actual-Model", ticket.model());
            response.setHeader("X-TokenFuse-Fallback", Boolean.toString(ticket.fallback()));
            body.put("model", ticket.model()).put("max_tokens", max);
            if (stream) body.putObject("stream_options").put("include_usage", true);
            HttpRequest upstream = HttpRequest.newBuilder(URI.create(ticket.endpoint() + "/v1/chat/completions"))
                    .timeout(Duration.ofMillis(timeout))
                    .header("Authorization", "Bearer " + ticket.secret())
                    .header("Content-Type", "application/json")
                    .header("X-Request-Id", ticket.id())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            var result = client.send(upstream, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream input = result.body()) {
                if (result.statusCode() != 200) {
                    error(response, 502, "Provider error");
                    return;
                }
                var timer = deadlines.schedule(() -> {
                    try { input.close(); } catch (IOException ignored) {}
                }, timeout, TimeUnit.MILLISECONDS);
                try {
                    if (stream) forward(input, response, observed);
                    else {
                        byte[] out = input.readNBytes(MAX_BODY + 1);
                        if (out.length > MAX_BODY) throw new IOException("Oversized response");
                        observed.accept(new String(out, StandardCharsets.UTF_8), false);
                        response.setContentType("application/json");
                        response.getOutputStream().write(out);
                    }
                    fault = observed.fault(ticket.inspect());
                } finally {
                    timer.cancel(false);
                }
            }
        } catch (HttpTimeoutException ex) {
            fault = "TIMEOUT";
            error(response, 504, "Provider timeout");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            fault = "INTERRUPTED";
            error(response, 503, "Interrupted");
        } catch (IOException ex) {
            fault = "INTERRUPTED";
            if (!response.isCommitted()) error(response, 502, "Interrupted response");
        } finally {
            ledger.finish(ticket.line(), ticket.id(), observed.usage, fault);
        }
    }

    private void forward(InputStream input, HttpServletResponse response, Observation observed) throws IOException {
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        var out = response.getOutputStream();
        var buffer = new BufferedInputStream(input);
        var line = new ByteArrayOutputStream();
        int count = 0;
        int b;
        while ((b = buffer.read()) != -1) {
            if (++count > MAX_BODY) throw new IOException("Oversized stream");
            if (b != '\n') {
                line.write(b);
                continue;
            }
            String value = line.toString(StandardCharsets.UTF_8).stripTrailing();
            if (value.startsWith("data:")) observed.accept(value.substring(5).trim(), true);
            line.writeTo(out);
            out.write('\n');
            line.reset();
            if (value.isEmpty()) {
                out.flush();
                if (observed.done) break;
            }
        }
    }

    private void error(HttpServletResponse res, int status, String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        json.writeValue(res.getOutputStream(), Map.of("error", Map.of("message", message)));
    }
}
