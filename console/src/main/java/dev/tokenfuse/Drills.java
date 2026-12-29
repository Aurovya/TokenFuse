package dev.tokenfuse;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@RestController
public class Drills {
    private final Registry registry;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final URI relay;
    private final String stub;
    private final HttpClient http = HttpClient.newHttpClient();

    public Drills(Registry registry,JdbcTemplate db,ObjectMapper mapper,@Value("${RELAY_URL}") URI relay,
                  @Value("${STUB_URL:}") String stub) {
        this.registry=registry;
        this.db=db;
        this.mapper=mapper;
        this.relay=relay;
        this.stub=stub;
    }

    @PostMapping("/api/drills/{scenario}")
    Map<String,Object> run(@SessionAttribute Access.User user,@PathVariable String scenario,
                           @RequestParam String provider) throws IOException, InterruptedException {
        user.require(user.sandbox() && db.queryForObject("""
            SELECT COUNT(*) FROM provider WHERE id=? AND owner=? AND enabled=1 AND endpoint=?
            """,Integer.class,provider,user.name(),stub)==1);
        int count = switch (scenario) {
            case "FREE_BURST_BLOCK" -> 15;
            case "VIP_FALLBACK_SAVE" -> 8;
            case "SILENT_BROKEN_JSON" -> 12;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        };
        var policy = new Registry.Policy(scenario+" · "+UUID.randomUUID().toString().substring(0,6),provider,true,
                count==8?12000:0,0,count==15?2:0,count==8?"FALLBACK":"BLOCK","deepseek-chat",
                "qwen-turbo",count==12,"primary","secondary",1,true);
        // Eight discounted calls at 2,000 micros each, using a 1,500-token output reservation.
        var line = registry.issue(user,policy);
        try {
            for (int i=0;i<count;i++) {
                var body = Map.of("messages",List.of(Map.of("role","user","content",count==12?"broken":"hello")),
                        "max_tokens",count==8?1500:500);
                var request = HttpRequest.newBuilder(relay.resolve("/v1/chat/completions"))
                        .header("Content-Type","application/json").header("X-End-User-Id","demo")
                        .header("Authorization","Bearer "+line.get("plainSubKey")).timeout(Duration.ofSeconds(10))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build();
                int code = http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode();
                if (code!=(count==15 && i>=2 ? 429 : 200)) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
            }
        } finally {
            db.update("UPDATE business_line SET enabled=0 WHERE id=?",line.get("id"));
        }
        return Map.of("line",line.get("id"),"calls",count);
    }
}
