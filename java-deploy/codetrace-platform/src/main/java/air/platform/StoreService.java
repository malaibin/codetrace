package air.platform;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class StoreService {
    private static final Logger log = LoggerFactory.getLogger(StoreService.class);

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final PlatformProperties props;
    private final EmbeddingService embedding;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Object claimLock = new Object();

    public StoreService(JdbcTemplate db, TransactionTemplate tx, PlatformProperties props, EmbeddingService embedding) {
        this.db = db;
        this.tx = tx;
        this.props = props;
        this.embedding = embedding;
    }

    public String tbl(String name) {
        return props.getTablePrefix() + name;
    }

    public String dump(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    @PostConstruct
    public void initSchema() {
        for (String svc : List.of("order", "payment", "ticket")) {
            String t = tbl(svc + "_records");
            db.execute("CREATE TABLE IF NOT EXISTS " + t + " (" +
                    "oid VARCHAR(24) PRIMARY KEY, " +
                    "channel VARCHAR(8) NOT NULL, " +
                    "state VARCHAR(32) NOT NULL, " +
                    "ref VARCHAR(40), " +
                    "trace CHAR(32) NOT NULL, " +
                    "created TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3), " +
                    "changed TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)" +
                    ")");
            tryCreateIndex("CREATE INDEX idx_" + t + "_time ON " + t + "(created)");
            tryCreateIndex("CREATE INDEX idx_" + t + "_trace ON " + t + "(trace)");
        }
        db.execute("CREATE TABLE IF NOT EXISTS " + tbl("tasks") + " (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "question VARCHAR(500) NOT NULL, " +
                "oid VARCHAR(32) NOT NULL, " +
                "created DOUBLE NOT NULL, " +
                "status VARCHAR(24) NOT NULL, " +
                "report LONGTEXT, " +
                "parent BIGINT, " +
                "incident BIGINT, " +
                "mode VARCHAR(16) NOT NULL" +
                ")");
        db.execute("CREATE TABLE IF NOT EXISTS " + tbl("steps") + " (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "task BIGINT NOT NULL, " +
                "ts DOUBLE NOT NULL, " +
                "tool VARCHAR(64) NOT NULL, " +
                "ms INT NOT NULL, " +
                "detail VARCHAR(255) NOT NULL" +
                ")");
        tryCreateIndex("CREATE INDEX idx_" + tbl("steps") + "_task ON " + tbl("steps") + "(task, id)");
        db.execute("CREATE TABLE IF NOT EXISTS " + tbl("cards") + " (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "task BIGINT NOT NULL, " +
                "oid VARCHAR(32) NOT NULL, " +
                "title VARCHAR(255) NOT NULL, " +
                "cause VARCHAR(32) NOT NULL, " +
                "symptom TEXT NOT NULL, " +
                "path VARCHAR(255) NOT NULL, " +
                "exclusions TEXT NOT NULL, " +
                "state VARCHAR(24) NOT NULL, " +
                "created DOUBLE NOT NULL, " +
                "attempts INT DEFAULT 0, " +
                "retry DOUBLE DEFAULT 0, " +
                "reviewer VARCHAR(64) NOT NULL, " +
                "embedding MEDIUMBLOB, " +
                "active_task BIGINT UNIQUE" +
                ")");
        db.execute("CREATE TABLE IF NOT EXISTS " + tbl("incidents") + " (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "opened DOUBLE NOT NULL, " +
                "status VARCHAR(24) NOT NULL, " +
                "oid VARCHAR(32) NOT NULL, " +
                "updated DOUBLE NOT NULL, " +
                "reviewed TINYINT DEFAULT 0" +
                ")");
        db.execute("CREATE TABLE IF NOT EXISTS " + tbl("alerts") + " (" +
                "alert_key VARCHAR(128) PRIMARY KEY, " +
                "incident BIGINT NOT NULL, " +
                "name VARCHAR(64) NOT NULL, " +
                "service VARCHAR(32) NOT NULL, " +
                "start_ts DOUBLE NOT NULL, " +
                "status VARCHAR(24) NOT NULL, " +
                "count INT NOT NULL" +
                ")");
        db.execute("CREATE TABLE IF NOT EXISTS " + tbl("subscriptions") + " (" +
                "recipient VARCHAR(128) PRIMARY KEY, " +
                "enabled TINYINT NOT NULL" +
                ")");
        db.execute("CREATE TABLE IF NOT EXISTS " + tbl("outbox") + " (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "incident BIGINT NOT NULL, " +
                "phase VARCHAR(32) NOT NULL, " +
                "recipient VARCHAR(128) NOT NULL, " +
                "body TEXT NOT NULL, " +
                "status VARCHAR(24) NOT NULL, " +
                "tries INT DEFAULT 0, " +
                "retry DOUBLE DEFAULT 0, " +
                "created DOUBLE NOT NULL, " +
                "UNIQUE KEY uk_outbox (incident, phase, recipient)" +
                ")");

        db.update("INSERT INTO " + tbl("subscriptions") + "(recipient, enabled) " +
                "SELECT 'oncall@example.invalid', 1 WHERE NOT EXISTS (" +
                "SELECT 1 FROM " + tbl("subscriptions") + " WHERE recipient='oncall@example.invalid')");
        db.update("UPDATE " + tbl("tasks") + " SET status='queued' WHERE status='running'");
        db.update("UPDATE " + tbl("outbox") + " SET status='pending' WHERE status='sending'");
    }

    private void tryCreateIndex(String sql) {
        try {
            db.execute(sql);
        } catch (Exception ignored) {
            // Index already exists
        }
    }

    public double nowSec() {
        return System.currentTimeMillis() / 1000.0;
    }

    public long insertAndReturnId(String sql, Object... args) {
        KeyHolder holder = new GeneratedKeyHolder();
        db.update(conn -> {
            PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, holder);
        return Objects.requireNonNull(holder.getKey()).longValue();
    }

    public long enqueueTask(String question, String oid, Long parent, Long incident, String mode) {
        return insertAndReturnId(
                "INSERT INTO " + tbl("tasks") + "(question,oid,created,status,parent,incident,mode) VALUES(?,?,?,'queued',?,?,?)",
                question, oid, nowSec(), parent, incident, mode
        );
    }

    public Map<String, Object> claimNextQueuedTask() {
        synchronized (claimLock) {
            return tx.execute(status -> {
                List<Map<String, Object>> found = db.queryForList(
                        "SELECT id,question,oid,created,status,report,parent,incident,mode FROM " + tbl("tasks") +
                                " WHERE status='queued' ORDER BY id LIMIT 1"
                );
                if (found.isEmpty()) {
                    return null;
                }
                Map<String, Object> task = toLowerKeys(found.get(0));
                long id = ((Number) task.get("id")).longValue();
                int updated = db.update("UPDATE " + tbl("tasks") + " SET status='running' WHERE id=? AND status='queued'", id);
                return updated == 1 ? task : null;
            });
        }
    }

    public void finishTask(long id, String status, String reportJson) {
        db.update("UPDATE " + tbl("tasks") + " SET status=?, report=? WHERE id=?", status, reportJson, id);
    }

    public void addStep(long taskId, double ts, String tool, int ms, String detail) {
        db.update("INSERT INTO " + tbl("steps") + "(task,ts,tool,ms,detail) VALUES(?,?,?,?,?)",
                taskId, ts, tool, ms, detail);
    }

    public Map<String, Object> getTask(long id) {
        List<Map<String, Object>> found = db.queryForList(
                "SELECT id,question,oid,created,status,report,parent,incident,mode FROM " + tbl("tasks") + " WHERE id=?",
                id
        );
        if (found.isEmpty()) {
            return null;
        }
        Map<String, Object> t = toLowerKeys(found.get(0));
        String reportStr = (String) t.get("report");
        if (reportStr != null && !reportStr.isBlank()) {
            try {
                t.put("report", mapper.readValue(reportStr, Map.class));
            } catch (Exception e) {
                t.put("report", null);
            }
        } else {
            t.put("report", null);
        }
        List<Map<String, Object>> steps = queryList(
                "SELECT id,task,ts,tool,ms,detail FROM " + tbl("steps") + " WHERE task=? ORDER BY id",
                id
        );
        t.put("steps", steps);
        return t;
    }

    public List<Map<String, Object>> recentTasks(int limit) {
        return queryList(
                "SELECT id,question,oid,created,status,incident FROM " + tbl("tasks") + " ORDER BY id DESC LIMIT ?",
                limit
        );
    }

    public List<Map<String, Object>> orders(String oid, int limit) {
        String base = "SELECT o.oid, o.channel, o.state, " +
                "CASE WHEN o.ref IS NULL THEN NULL ELSE CONCAT('***', RIGHT(o.ref, 4)) END AS masked, " +
                "o.trace, " +
                "o.created AS created_ts, " +
                "p.state AS payment, " +
                "t.state AS ticket, " +
                "CASE WHEN t.ref IS NULL THEN NULL ELSE CONCAT('***', RIGHT(t.ref, 4)) END AS number " +
                "FROM " + tbl("order_records") + " o " +
                "LEFT JOIN " + tbl("payment_records") + " p ON o.oid = p.oid " +
                "LEFT JOIN " + tbl("ticket_records") + " t ON o.oid = t.oid ";
        List<Map<String, Object>> rows = (oid != null && !oid.isBlank())
                ? queryList(base + "WHERE o.oid=? ORDER BY o.created DESC LIMIT ?", oid, limit)
                : queryList(base + "ORDER BY o.created DESC LIMIT ?", limit);
        for (Map<String, Object> r : rows) {
            Object raw = r.remove("created_ts");
            long ms = 0L;
            if (raw instanceof java.sql.Timestamp ts) {
                ms = ts.getTime();
            } else if (raw instanceof java.time.LocalDateTime ldt) {
                ms = ldt.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
            } else if (raw instanceof Number n) {
                ms = n.longValue();
            }
            r.put("ts", ms);
        }
        return rows;
    }

    public long countImpact(long startMs, long endMs, String state) {
        String sql = "SELECT COUNT(DISTINCT oid) FROM " + tbl("order_records") +
                " WHERE created BETWEEN ? AND ? AND state=?";
        Long n = db.queryForObject(sql, Long.class, new java.sql.Timestamp(startMs), new java.sql.Timestamp(endMs), state);
        return n == null ? 0L : n;
    }

    public List<Map<String, Object>> listCards(int limit) {
        return queryList(
                "SELECT id,task,oid,title,cause,symptom,path,exclusions,state,created,attempts,retry,reviewer FROM " +
                        tbl("cards") + " ORDER BY id DESC LIMIT ?",
                limit
        );
    }

    public Long findCardTaskId(long cardId) {
        List<Long> ids = db.queryForList("SELECT task FROM " + tbl("cards") + " WHERE id=?", Long.class, cardId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    public Long reviseCard(long taskId, String oid, Map<String, String> data, String reviewer, Long previousCardId) {
        try {
            return tx.execute(status -> {
                if (previousCardId != null) {
                    int updated = db.update(
                            "UPDATE " + tbl("cards") + " SET state='withdrawn', active_task=NULL, embedding=NULL " +
                                    "WHERE id=? AND task=? AND state!='withdrawn'",
                            previousCardId, taskId
                    );
                    if (updated == 0) {
                        throw new IllegalStateException("修订已失效");
                    }
                }
                if (data == null) {
                    return null;
                }
                return insertAndReturnId(
                        "INSERT INTO " + tbl("cards") +
                                "(task,oid,title,cause,symptom,path,exclusions,state,created,reviewer,active_task) " +
                                "VALUES(?,?,?,?,?,?,?,'pending',?,?,?)",
                        taskId,
                        oid,
                        data.get("title"),
                        data.get("cause"),
                        data.get("symptom"),
                        data.get("path"),
                        data.get("exclusions"),
                        nowSec(),
                        reviewer,
                        taskId
                );
            });
        } catch (DataIntegrityViolationException e) {
            throw new IllegalStateException("已审核或版本已失效，请刷新知识库", e);
        }
    }

    public void indexPendingCards() {
        List<Map<String, Object>> rows = queryList(
                "SELECT id,symptom,title,exclusions,attempts FROM " + tbl("cards") +
                        " WHERE state='pending' AND retry<=? ORDER BY id LIMIT 4",
                nowSec()
        );
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            int attempts = ((Number) row.get("attempts")).intValue();
            try {
                String text = row.get("symptom") + " " + row.get("title") + " " + row.get("exclusions");
                byte[] vec = EmbeddingService.toBytes(embedding.encode(text, false));
                db.update("UPDATE " + tbl("cards") + " SET state='ready', embedding=? WHERE id=? AND state='pending'",
                        vec, id);
            } catch (Exception ex) {
                log.warn("Card {} embedding failed: {}", id, ex.getMessage());
                int[] delays = {5, 30, 120, 120};
                String nextState = attempts >= 3 ? "failed" : "pending";
                db.update("UPDATE " + tbl("cards") + " SET state=?, attempts=attempts+1, retry=? WHERE id=? AND state='pending'",
                        nextState, nowSec() + delays[Math.min(3, attempts)], id);
            }
        }
    }

    public List<Map<String, Object>> searchCards(String text, String excludeOid) {
        float[] qVec = embedding.encode(text, true);
        String excl = excludeOid == null ? "" : excludeOid;
        List<Map<String, Object>> candidates = db.query(
                "SELECT id,task,oid,title,cause,symptom,path,exclusions,state,created,attempts,retry,reviewer,embedding FROM " +
                        tbl("cards") + " WHERE state='ready' AND oid<>?",
                (rs, rowNum) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("task", rs.getLong("task"));
                    m.put("oid", rs.getString("oid"));
                    m.put("title", rs.getString("title"));
                    m.put("cause", rs.getString("cause"));
                    m.put("symptom", rs.getString("symptom"));
                    m.put("path", rs.getString("path"));
                    m.put("exclusions", rs.getString("exclusions"));
                    m.put("state", rs.getString("state"));
                    m.put("created", rs.getDouble("created"));
                    m.put("attempts", rs.getInt("attempts"));
                    m.put("retry", rs.getDouble("retry"));
                    m.put("reviewer", rs.getString("reviewer"));
                    byte[] raw = rs.getBytes("embedding");
                    float[] vec = EmbeddingService.fromBytes(raw);
                    double score = EmbeddingService.cosine(qVec, vec);
                    m.put("score", Math.round(score * 10000.0) / 10000.0);
                    return m;
                },
                excl
        );
        candidates.sort(Comparator.comparingDouble((Map<String, Object> m) -> ((Number) m.get("score")).doubleValue()).reversed());
        return candidates.size() <= 3 ? candidates : new ArrayList<>(candidates.subList(0, 3));
    }

    // ---- Incidents, Alerts, Subscriptions & Outbox (In-App Mail) ----

    public Map<String, Object> findAlertByKey(String key) {
        List<Map<String, Object>> list = queryList(
                "SELECT alert_key AS `key`, incident, name, service, start_ts AS `start`, status, count FROM " +
                        tbl("alerts") + " WHERE alert_key=?",
                key
        );
        return list.isEmpty() ? null : list.get(0);
    }

    public void incrementAlertCount(String key) {
        db.update("UPDATE " + tbl("alerts") + " SET count=count+1 WHERE alert_key=?", key);
    }

    public void resolveAlert(String key) {
        db.update("UPDATE " + tbl("alerts") + " SET status='resolved' WHERE alert_key=?", key);
    }

    public boolean hasFiringAlerts(long incidentId) {
        Integer n = db.queryForObject(
                "SELECT COUNT(1) FROM " + tbl("alerts") + " WHERE incident=? AND status='firing'",
                Integer.class, incidentId
        );
        return n != null && n > 0;
    }

    public void markIncidentRecovered(long incidentId) {
        db.update("UPDATE " + tbl("incidents") + " SET status='recovered', updated=? WHERE id=?", nowSec(), incidentId);
    }

    public List<Map<String, Object>> activeIncidentCandidates(double startTs) {
        return queryList(
                "SELECT i.id, i.oid, a.service FROM " + tbl("incidents") + " i JOIN " + tbl("alerts") + " a ON i.id=a.incident " +
                        "WHERE i.status='active' AND ABS(a.start_ts - ?) <= 180 ORDER BY i.id DESC",
                startTs
        );
    }

    public boolean hasNearbyAlert(long incidentId, double startTs) {
        Integer n = db.queryForObject(
                "SELECT COUNT(1) FROM " + tbl("alerts") + " WHERE incident=? AND ABS(start_ts - ?) <= 60",
                Integer.class, incidentId, startTs
        );
        return n != null && n > 0;
    }

    public long createIncident(double now, String oid) {
        return insertAndReturnId(
                "INSERT INTO " + tbl("incidents") + "(opened,status,oid,updated,reviewed) VALUES(?,'active',?,?,0)",
                now, oid, now
        );
    }

    public void insertAlert(String key, long incidentId, String name, String service, double startTs) {
        db.update("INSERT INTO " + tbl("alerts") + "(alert_key,incident,name,service,start_ts,status,count) VALUES(?,?,?,?,?,'firing',1)",
                key, incidentId, name, service, startTs);
    }

    public List<Map<String, Object>> alertsForIncident(long incidentId) {
        return queryList(
                "SELECT alert_key AS `key`, incident, name, service, start_ts AS `start`, status, count FROM " +
                        tbl("alerts") + " WHERE incident=?",
                incidentId
        );
    }

    public Map<String, Object> getIncident(long id) {
        List<Map<String, Object>> rows = queryList(
                "SELECT id,opened,status,oid,updated,reviewed FROM " + tbl("incidents") + " WHERE id=?", id
        );
        if (rows.isEmpty()) {
            return null;
        }
        return enrichIncident(rows.get(0));
    }

    public List<Map<String, Object>> listIncidents(int limit) {
        List<Map<String, Object>> rows = queryList(
                "SELECT id,opened,status,oid,updated,reviewed FROM " + tbl("incidents") + " ORDER BY id DESC LIMIT ?",
                limit
        );
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            out.add(enrichIncident(r));
        }
        return out;
    }

    private Map<String, Object> enrichIncident(Map<String, Object> i) {
        long n = ((Number) i.get("id")).longValue();
        i.put("alerts", alertsForIncident(n));
        i.put("notices", queryList(
                "SELECT phase,recipient,status,tries FROM " + tbl("outbox") + " WHERE incident=? ORDER BY id", n));
        i.put("tasks", queryList(
                "SELECT id,status FROM " + tbl("tasks") + " WHERE incident=? ORDER BY id", n));
        return i;
    }

    public void reviewIncident(long id) {
        db.update("UPDATE " + tbl("incidents") + " SET reviewed=1 WHERE id=?", id);
    }

    public void upsertSubscription(String recipient, boolean enabled) {
        int flag = enabled ? 1 : 0;
        int updated = db.update("UPDATE " + tbl("subscriptions") + " SET enabled=? WHERE recipient=?", flag, recipient);
        if (updated == 0) {
            db.update("INSERT INTO " + tbl("subscriptions") + "(recipient,enabled) VALUES(?,?)", recipient, flag);
        }
    }

    public List<Map<String, Object>> listSubscriptions() {
        return queryList("SELECT recipient,enabled FROM " + tbl("subscriptions") + " ORDER BY recipient");
    }

    public void notifyIncident(long incidentId, String phase, String summary) {
        String link = (props.getPublicUrl() != null && !props.getPublicUrl().isBlank())
                ? props.getPublicUrl().replaceAll("/+$", "") + "/#events"
                : "/#events";
        String body = summary + "\n请核对存量订单。报告 " + link;
        List<String> recipients = db.queryForList(
                "SELECT recipient FROM " + tbl("subscriptions") + " WHERE enabled=1", String.class);
        double now = nowSec();
        for (String r : recipients) {
            try {
                db.update("INSERT INTO " + tbl("outbox") +
                                "(incident,phase,recipient,body,status,tries,retry,created) VALUES(?,?,?,?,'pending',0,0,?)",
                        incidentId, phase, r, body, now);
            } catch (DataIntegrityViolationException ignored) {
                // Idempotent on (incident, phase, recipient)
            }
        }
    }

    public void dispatchOutbox() {
        List<Map<String, Object>> pending = queryList(
                "SELECT id,incident,phase,recipient,body,tries FROM " + tbl("outbox") +
                        " WHERE status='pending' AND retry<=? ORDER BY id LIMIT 10",
                nowSec()
        );
        for (Map<String, Object> msg : pending) {
            long id = ((Number) msg.get("id")).longValue();
            // Deliver to built-in notification inbox (no external Mailpit needed)
            db.update("UPDATE " + tbl("outbox") + " SET status='sent', tries=tries+1 WHERE id=?", id);
        }
    }

    public List<Map<String, Object>> listMailbox(int limit) {
        return queryList(
                "SELECT id,incident,phase,recipient,body,status,tries,created FROM " + tbl("outbox") +
                        " ORDER BY id DESC LIMIT ?",
                limit
        );
    }

    private List<Map<String, Object>> queryList(String sql, Object... args) {
        List<Map<String, Object>> raw = db.queryForList(sql, args);
        List<Map<String, Object>> out = new ArrayList<>(raw.size());
        for (Map<String, Object> row : raw) {
            out.add(toLowerKeys(row));
        }
        return out;
    }

    private static Map<String, Object> toLowerKeys(Map<String, Object> raw) {
        Map<String, Object> map = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            map.put(e.getKey().toLowerCase(), e.getValue());
        }
        return map;
    }
}
