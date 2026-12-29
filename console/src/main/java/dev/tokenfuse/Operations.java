package dev.tokenfuse;

import dev.tokenfuse.Access.User;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

@RestController
@RequestMapping("/api")
public class Operations {
    private final JdbcTemplate db;
    private final Registry registry;
    private final Dispatch dispatch;

    public Operations(JdbcTemplate db, Registry registry, Dispatch dispatch) {
        this.db = db;
        this.registry = registry;
        this.dispatch = dispatch;
    }

    @GetMapping("/overview")
    Map<String,Object> overview(@SessionAttribute User user, @RequestParam(defaultValue="false") boolean sandbox) {
        long start = Ledger.midnight(System.currentTimeMillis());
        var lines = db.queryForList("""
            SELECT l.id,l.label,COUNT(c.id) calls,COALESCE(SUM(c.cost),0) cost,
              COALESCE(SUM(IF(c.cost IS NULL,c.reserved,0)),0) pending,
              COALESCE(SUM(c.state='BLOCKED'),0) blocked,COALESCE(SUM(c.downgraded),0) fallback,
              (SELECT COUNT(*) FROM incident i WHERE i.line_id=l.id AND i.active=1) incidents
            FROM business_line l LEFT JOIN model_call c ON c.line_id=l.id AND c.started>=?
            WHERE (? OR l.owner=?) AND l.sandbox=? GROUP BY l.id,l.label ORDER BY cost DESC
            """,start,user.admin(),user.name(),sandbox);
        var visitors = db.queryForList("""
            SELECT c.visitor,SUM(COALESCE(c.cost,0)) cost,COUNT(*) calls
            FROM model_call c JOIN business_line l ON l.id=c.line_id
            WHERE (? OR l.owner=?) AND l.sandbox=? AND c.started>=?
            GROUP BY c.visitor ORDER BY cost DESC LIMIT 5
            """,user.admin(),user.name(),sandbox,start);
        return Map.of("lines",lines,"visitors",visitors,"since",start);
    }

    @GetMapping("/{kind:calls|incidents|deliveries}")
    List<Map<String,Object>> list(@SessionAttribute User user, @PathVariable String kind,
            @RequestParam(defaultValue="") String line, @RequestParam(defaultValue="") String reason,
            @RequestParam(defaultValue="") String state, @RequestParam(defaultValue="") String visitor,
            @RequestParam(defaultValue="") String incident, @RequestParam(defaultValue="1") int page) {
        if (!line.isEmpty()) registry.line(user,line);
        if (page<1 || page>1000000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String query = switch (kind) {
            case "calls" -> "SELECT c.*,l.label,l.sandbox FROM model_call c";
            case "incidents" -> """
                SELECT c.*,l.label,l.sandbox,CASE WHEN c.resolved IS NOT NULL THEN 'RESOLVED'
                  WHEN c.assigned IS NOT NULL THEN 'ACK' ELSE 'OPEN' END AS state FROM incident c
                """;
            default -> "SELECT c.*,l.label,l.sandbox FROM delivery c";
        };
        query += " JOIN business_line l ON l.id=c.line_id WHERE (? OR l.owner=?)";
        List<Object> args = new ArrayList<>(List.of(user.admin(),user.name()));
        if (!line.isEmpty()) { query+=" AND l.id=?"; args.add(line); }
        if (!incident.isEmpty() && !kind.equals("incidents")) { query+=" AND c.incident_id=?"; args.add(incident); }
        if (!reason.isEmpty() && !kind.equals("deliveries")) { query+=" AND c.reason=?"; args.add(reason); }
        if (!visitor.isEmpty() && kind.equals("calls")) { query+=" AND c.visitor=?"; args.add(visitor); }
        if (!state.isEmpty() && !kind.equals("deliveries")) { query+=" HAVING state=?"; args.add(state); }
        query += switch (kind) {
            case "calls" -> " ORDER BY c.started DESC,c.id";
            case "incidents" -> " ORDER BY c.last_hit DESC,c.id";
            default -> " ORDER BY c.available DESC,c.id";
        };
        args.add((page-1)*25);
        return db.queryForList(query + " LIMIT 25 OFFSET ?", args.toArray());
    }

    @PostMapping("/incidents/{id}/{action:ack|resolve|escalate}")
    void act(@SessionAttribute User user, @PathVariable String id, @PathVariable String action) {
        var rows = db.queryForList("SELECT line_id FROM incident WHERE id=?",String.class,id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var line = registry.line(user,rows.get(0));
        long now = System.currentTimeMillis();
        int changed = switch(action) {
            case "ack" -> db.update("""
                UPDATE incident SET assigned=?,acknowledged=? WHERE id=? AND active=1 AND assigned IS NULL
                """, user.name(),now,id);
            case "resolve" -> db.update("""
                UPDATE incident SET active=NULL,resolved=? WHERE id=? AND active=1 AND assigned IS NOT NULL
                AND (? OR assigned=?)
                """,now,id,user.admin(),user.name());
            default -> {
                user.require(user.sandbox() && Boolean.TRUE.equals(line.get("sandbox")));
                yield dispatch.escalate(id,now,true);
            }
        };
        if (changed!=1) throw new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
