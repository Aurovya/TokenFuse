package dev.tokenfuse;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Component
public class Dispatch {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Events events;
    private final Ledger ledger;
    private final ObjectMapper json;
    private final Map<String,URI> endpoints;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public Dispatch(JdbcTemplate db, TransactionTemplate tx, Events events, Ledger ledger, ObjectMapper json,
                    @Value("${PRIMARY_HOOK}") URI primary, @Value("${SECONDARY_HOOK}") URI secondary) {
        this.db=db;
        this.tx=tx;
        this.events=events;
        this.ledger=ledger;
        this.json=json;
        endpoints=Map.of("primary",primary,"secondary",secondary);
    }

    int escalate(String id, long now, boolean force) {
        return tx.execute(status -> {
            int changed = db.update("""
                UPDATE incident SET escalated=? WHERE id=? AND active=1 AND assigned IS NULL
                  AND escalated IS NULL AND (due<=? OR ?)
                """,now,id,now,force);
            if (changed==1) {
                String line = db.queryForObject("SELECT line_id FROM incident WHERE id=?", String.class,id);
                events.enqueue(line,id,2,now);
            }
            return changed;
        });
    }

    @Scheduled(fixedDelay=1000)
    void sweep() {
        long now = System.currentTimeMillis();
        db.queryForList("""
            SELECT id FROM incident WHERE active=1 AND assigned IS NULL AND escalated IS NULL AND due<=? LIMIT 100
            """,String.class,now).forEach(id -> escalate(id,now,false));
        recover(now);
        deliver(now);
    }

    void recover(long now) {
        for (var row : db.queryForList("""
            SELECT id,line_id FROM model_call WHERE state='RESERVED' AND started<? LIMIT 100
            """, now-180_000)) {
            ledger.finish((String)row.get("line_id"),(String)row.get("id"),null,"EXPIRED");
        }
    }

    private void deliver(long now) {
        var jobs = db.queryForList("""
            SELECT d.*,i.reason,i.summary FROM delivery d LEFT JOIN incident i ON d.incident_id=i.id
            WHERE d.status IN ('PENDING','SENDING') AND d.available<=? ORDER BY d.available LIMIT 20
            """,now);
        for (var job : jobs) send(job);
    }

    private void send(Map<String,Object> job) {
        String id = (String)job.get("id");
        String batch = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        int attempt = (int)job.get("attempts")+1;
        if (db.update("""
            UPDATE delivery SET status='SENDING',batch=?,attempts=attempts+1,available=?
            WHERE id=? AND status IN ('PENDING','SENDING') AND available<=? AND attempts=?
            """,batch,now+15_000,id,now,attempt-1)!=1) return;
        String text = job.get("incident_id")==null ? "TokenFuse 通道测试" :
                "L"+job.get("level_no")+" 事故 "+job.get("incident_id")+" "+job.get("reason")+" "+job.get("summary");
        boolean accepted = false;
        try {
            byte[] payload = json.writeValueAsBytes(Map.of("msgtype","text","text",Map.of("content",text)));
            var req = HttpRequest.newBuilder(endpoints.get(job.get("channel")))
                    .header("Content-Type","application/json").header("Idempotency-Key",id)
                    .header("X-Dispatch-Id",batch).timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
            var result = http.send(req,HttpResponse.BodyHandlers.ofByteArray());
            var reply = json.readTree(result.body());
            accepted = result.statusCode()==200 && reply!=null && reply.path("errcode").asInt(-1)==0;
        } catch (IOException ex) {
            accepted=false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        receipt(id,batch,attempt,accepted);
    }

    void receipt(String id, String batch, int attempt, boolean accepted) {
        long now = System.currentTimeMillis();
        String state = accepted ? "DELIVERED" : attempt>=5 ? "FAILED" : "PENDING";
        db.update("""
            UPDATE delivery SET status=?,available=?,completed=? WHERE id=? AND batch=? AND status='SENDING'
            """,state,now + (1000L << Math.min(attempt,6)),state.equals("PENDING")?null:now,id,batch);
    }
}
