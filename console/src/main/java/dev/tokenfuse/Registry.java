package dev.tokenfuse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.net.URI;
import java.util.*;
import dev.tokenfuse.Access.User;

@RestController
@RequestMapping("/api")
public class Registry {
    record Provider(String label, String endpoint, String secret) {}
    record Policy(String label, String provider, boolean enabled, long daily, long burst, int rpm, String policy,
                  String model, String backup, boolean detectJson, String primaryChannel, String escalationChannel,
                  int escalateMinutes, boolean sandbox) {}

    private final JdbcTemplate db;
    private final Vault vault;
    private final Events events;
    private final List<String> endpoints;

    public Registry(JdbcTemplate db, Vault vault, Events events, @Value("${UPSTREAMS}") List<String> endpoints) {
        this.db = db;
        this.vault = vault;
        this.events = events;
        this.endpoints = endpoints;
        for (String url : endpoints) {
            URI uri = URI.create(url);
            check(uri.getHost() != null && Set.of("https","http").contains(uri.getScheme())
                    && uri.getRawUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                    && !url.endsWith("/"));
        }
    }

    private static void check(boolean valid) {
        if (!valid) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    private static boolean label(String s) {
        return s != null && !s.isBlank() && s.length() <= 64;
    }

    Map<String,Object> line(User user, String id) {
        var rows = db.queryForList("SELECT * FROM business_line WHERE id=?", id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        user.owns(rows.get(0).get("owner"));
        return rows.get(0);
    }

    @GetMapping("/config")
    Map<String,Object> config(@SessionAttribute User user) {
        var providers = db.queryForList("""
            SELECT id,label,owner,endpoint,enabled FROM provider WHERE ? OR owner=? ORDER BY label
            """, user.admin(), user.name());
        var lines = db.queryForList("""
            SELECT id,owner,label,provider_id,hint,enabled,daily,burst,rpm,policy,model,backup,detect_json,
              primary_channel,escalation_channel,escalate_minutes,sandbox
            FROM business_line WHERE ? OR owner=? ORDER BY label
            """, user.admin(), user.name());
        return Map.of("providers", providers, "lines", lines, "models", Pricing.RATES, "endpoints", endpoints);
    }

    @PostMapping("/providers")
    Map<String,String> create(@SessionAttribute User user, @RequestBody Provider provider) {
        check(label(provider.label()) && provider.endpoint()!=null && endpoints.contains(provider.endpoint())
                && provider.secret()!=null && provider.secret().matches("[!-~]{1,1024}"));
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO provider(id,owner,label,endpoint,secret) VALUES(?,?,?,?,?)",
                id,user.name(),provider.label(),provider.endpoint(),vault.seal(id,provider.secret()));
        return Map.of("id",id);
    }

    @DeleteMapping("/providers/{id}")
    void disable(@SessionAttribute User user, @PathVariable String id) {
        if (db.update("UPDATE provider SET enabled=0 WHERE id=? AND (? OR owner=?)",
                id,user.admin(),user.name()) == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    @Transactional
    @PostMapping("/lines")
    public Map<String,String> issue(@SessionAttribute User user, @RequestBody Policy policy) {
        String key = vault.issue();
        String id = UUID.randomUUID().toString();
        save(user,id,policy,key);
        return Map.of("id", id, "plainSubKey", key);
    }

    @Transactional
    @PutMapping("/lines/{id}")
    public void update(@SessionAttribute User user, @PathVariable String id, @RequestBody Policy policy) {
        save(user,id,policy,null);
    }

    private void save(User user, String id, Policy p, String key) {
        check(label(p.label()) && p.provider()!=null && p.daily()>=0 && p.daily()<=1_000_000_000_000L
                && p.burst()>=0 && p.burst()<=1_000_000_000_000L && p.rpm()>=0 && p.rpm()<=100000
                && p.policy()!=null && Set.of("BLOCK","FALLBACK").contains(p.policy())
                && p.model()!=null && Pricing.RATES.containsKey(p.model())
                && p.backup()!=null && Pricing.RATES.containsKey(p.backup())
                && (!p.policy().equals("FALLBACK") || Pricing.RATES.get(p.backup()).output()<Pricing.RATES.get(p.model()).output())
                && p.escalateMinutes()>=1 && p.escalateMinutes()<=1440
                && "primary".equals(p.primaryChannel()) && "secondary".equals(p.escalationChannel()));
        var current = key==null ? line(user,id) : null;
        String owner = current==null ? user.name() : (String) current.get("owner");
        if (current!=null) check(Objects.equals(current.get("sandbox"),p.sandbox()));
        user.require(!p.sandbox() || user.sandbox());
        user.require(db.queryForObject("SELECT COUNT(*) FROM provider WHERE id=? AND enabled=1 AND owner=?",
                Integer.class, p.provider(),owner)==1);
        if (key!=null) {
            db.update("""
                INSERT INTO business_line(id,owner,key_hash,hint,sandbox,label,provider_id,enabled,daily,burst,rpm,
                  policy,model,backup,detect_json,primary_channel,escalation_channel,escalate_minutes)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,id,owner,vault.hash(key),key.substring(key.length()-6),p.sandbox(),p.label(),p.provider(),
                    p.enabled(),p.daily(),p.burst(),p.rpm(),p.policy(),p.model(),p.backup(),p.detectJson(),
                    p.primaryChannel(),p.escalationChannel(),p.escalateMinutes());
        } else {
            db.update("""
                UPDATE business_line SET label=?,provider_id=?,enabled=?,daily=?,burst=?,rpm=?,policy=?,model=?,
                  backup=?,detect_json=?,primary_channel=?,escalation_channel=?,escalate_minutes=? WHERE id=?
                """, p.label(),p.provider(),p.enabled(),p.daily(),p.burst(),p.rpm(),p.policy(),p.model(),p.backup(),
                    p.detectJson(),p.primaryChannel(),p.escalationChannel(),p.escalateMinutes(),id);
        }
    }

    @PostMapping("/lines/{id}/test")
    Map<String,String> test(@SessionAttribute User user,@PathVariable String id) {
        line(user,id);
        return Map.of("delivery",events.enqueue(id,null,0,System.currentTimeMillis()));
    }
}
