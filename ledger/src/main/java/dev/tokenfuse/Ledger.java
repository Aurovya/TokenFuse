package dev.tokenfuse;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

@Service
public class Ledger {
    public record Ticket(String id, String line, String model, boolean fallback, boolean inspect,
                         String endpoint, String secret, String block) {}
    public record Usage(long input, long output) {}

    public static class Rejected extends RuntimeException {
        public final int code;
        public Rejected(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private final JdbcTemplate db;
    private final Vault vault;
    private final Events events;

    public Ledger(JdbcTemplate db, Vault vault, Events events) {
        this.db = db;
        this.vault = vault;
        this.events = events;
    }

    public static long midnight(long now) {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        return Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli();
    }

    @Transactional
    public Ticket start(String token, String visitor, String client, int bytes, int maxTokens) {
        var rows = db.queryForList("SELECT * FROM business_line WHERE key_hash=? AND enabled=1 FOR UPDATE",
                vault.hash(token));
        if (rows.isEmpty()) throw new Rejected(401, "Invalid key");
        var line = rows.get(0);
        String id = (String) line.get("id");
        var providers = db.queryForList("SELECT * FROM provider WHERE id=? AND enabled=1", line.get("provider_id"));
        if (providers.isEmpty()) throw new Rejected(403, "Provider disabled");
        var provider = providers.get(0);
        if (db.queryForObject("SELECT COUNT(*) FROM model_call WHERE line_id=? AND client_id=?",
                Integer.class, id, client) > 0) throw new Rejected(409, "Duplicate request");

        long now = System.currentTimeMillis();
        int rpm = (int) line.get("rpm");
        String reason = null;
        if (rpm > 0 && db.queryForObject("""
            SELECT COUNT(*) FROM model_call WHERE line_id=? AND visitor=? AND started>=? AND state<>'BLOCKED'
            """, Integer.class, id, visitor, now - 60_000) >= rpm) reason = "RPM";

        long daily = (long) line.get("daily");
        long burst = (long) line.get("burst");
        long used = daily == 0 ? 0 : exposure(id, midnight(now));
        long recent = burst == 0 ? 0 : exposure(id, now - 300_000);
        String model = (String) line.get("model");
        long reserved = Pricing.reserve(model, bytes, maxTokens);
        boolean fallback = false;
        if (reason == null && !Pricing.fits(used, reserved, daily)) {
            String backup = (String) line.get("backup");
            long alternate = Pricing.reserve(backup, bytes, maxTokens);
            if ("FALLBACK".equals(line.get("policy")) && alternate < reserved
                    && Pricing.fits(used, alternate, daily + daily / 2)) {
                model = backup;
                reserved = alternate;
                fallback = true;
            } else reason = "DAILY";
        }
        if (reason == null && !Pricing.fits(recent, reserved, burst)) reason = "BURST";
        String call = UUID.randomUUID().toString();
        boolean blocked = reason != null;
        db.update("""
            INSERT INTO model_call(id,line_id,client_id,visitor,started,finished,model,downgraded,state,reserved,cost,reason)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """, call, id, client, visitor, now, blocked ? now : null, model, fallback, blocked ? "BLOCKED" : "RESERVED",
                blocked ? 0 : reserved, blocked ? 0 : null, reason);
        events.record(id, call, reason, now);
        return new Ticket(call, id, model, fallback, Boolean.TRUE.equals(line.get("detect_json")),
                (String) provider.get("endpoint"), blocked ? "" :
                vault.open((String) provider.get("id"), (String) provider.get("secret")), reason);
    }

    private long exposure(String line, long since) {
        return db.queryForObject("""
            SELECT COALESCE(SUM(COALESCE(cost,reserved)),0) FROM model_call WHERE line_id=? AND started>=?
            """, Long.class, line, since);
    }

    @Transactional
    public void finish(String line, String call, Usage usage, String fault) {
        db.queryForObject("SELECT id FROM business_line WHERE id=? FOR UPDATE", String.class, line);
        var rows = db.queryForList("SELECT * FROM model_call WHERE id=? AND line_id=? AND state='RESERVED'", call, line);
        if (rows.isEmpty()) return;
        var row = rows.get(0);
        long now = System.currentTimeMillis();
        String reason = fault;
        if (reason == null && usage == null) reason = "MISSING_USAGE";
        if (reason == null && Boolean.TRUE.equals(row.get("downgraded"))) reason = "FALLBACK";
        Long cost = usage == null ? null : Pricing.RATES.get(row.get("model")).charge(usage.input(), usage.output());
        int changed = db.update("""
            UPDATE model_call SET state=?,cost=?,input_tokens=?,output_tokens=?,finished=?,reason=?
            WHERE id=? AND state='RESERVED'
            """, usage == null ? "REVIEW" : "SETTLED", cost, usage == null ? null : usage.input(),
                usage == null ? null : usage.output(), now, reason, call);
        if (changed == 1) events.record(line, call, reason, now);
    }
}
