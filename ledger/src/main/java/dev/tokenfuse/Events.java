package dev.tokenfuse;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class Events {
    private final JdbcTemplate db;

    public Events(JdbcTemplate db) {
        this.db = db;
    }

    // Called under the line lock in the same transaction as the call's terminal transition.
    void record(String line, String call, String reason, long now) {
        if (reason == null) return;
        var active = db.queryForList("""
            SELECT id FROM incident WHERE line_id=? AND reason=? AND active=1 FOR UPDATE
            """, String.class, line, reason);
        if (!active.isEmpty()) {
            String id = active.get(0);
            db.update("UPDATE incident SET hits=hits+1,last_hit=? WHERE id=?", now, id);
            db.update("UPDATE model_call SET incident_id=? WHERE id=?", id, call);
            return;
        }
        var hits = db.queryForObject("""
            SELECT COUNT(*) FROM model_call
            WHERE line_id=? AND reason=? AND finished>=? AND incident_id IS NULL
            """, Integer.class, line, reason, now - 300_000);
        if (hits < 3) return;
        String id = UUID.randomUUID().toString();
        String advice = switch (reason) {
            case "BAD_JSON", "EMPTY" -> "检查模型输出格式、提示词与上游响应";
            case "BURST", "DAILY", "RPM" -> "检查调用流量和业务线预算，必要时调整策略";
            case "FALLBACK" -> "核对主模型余额与备用模型回答质量";
            default -> "检查上游可用性并核对待确认用量";
        };
        db.update("""
            INSERT INTO incident(id,line_id,reason,hits,opened,last_hit,due,summary)
            SELECT ?,id,?,?,?,?,? + escalate_minutes*60000,? FROM business_line WHERE id=?
            """, id, reason, hits, now, now, now, advice, line);
        db.update("""
            UPDATE model_call SET incident_id=?
            WHERE line_id=? AND reason=? AND finished>=? AND incident_id IS NULL
            """, id, line, reason, now - 300_000);
        enqueue(line, id, 1, now);
    }

    public String enqueue(String line, String incident, int level, long now) {
        String id = UUID.randomUUID().toString();
        db.update("""
            INSERT INTO delivery(id,line_id,incident_id,level_no,channel,status,available)
            SELECT ?,id,?,?,IF(?=2,escalation_channel,primary_channel),'PENDING',?
            FROM business_line WHERE id=?
            """, id, incident, level, level, now, line);
        return id;
    }
}
