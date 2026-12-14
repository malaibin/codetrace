package air.lab;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@SpringBootApplication
@EnableConfigurationProperties(LabProperties.class)
@RestController
public class LabApplication {

    public static void main(String[] args) {
        SpringApplication.run(LabApplication.class, args);
    }

    private final LabProperties props;
    private final String service;
    private final String instance;
    private final String table;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final MeterRegistry metrics;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    private Release current;

    public LabApplication(LabProperties props, JdbcTemplate db, TransactionTemplate tx, MeterRegistry metrics) {
        this.props = props;
        String envSvc = System.getenv("SERVICE");
        this.service = (envSvc != null && !envSvc.isBlank()) ? envSvc.trim() : props.getService();
        this.props.setService(this.service);
        this.table = this.props.tableName();
        this.instance = resolveInstance(props, this.service);
        this.db = db;
        this.tx = tx;
        this.metrics = metrics;
        metrics.counter("ct.ticket.calls");
        metrics.counter("ct.ticket.errors");
    }

    private static String resolveInstance(LabProperties props, String service) {
        if (props.getInstance() != null && !props.getInstance().isBlank()) {
            return props.getInstance().trim();
        }
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (Exception ignored) {
                host = "local";
            }
        }
        return service + "@" + host;
    }

    @PostConstruct
    public void initSchema() throws IOException {
        Files.createDirectories(Path.of(props.getLogsDir()));
        Files.createDirectories(Path.of(props.getReleasesDir()));
        String sql = "CREATE TABLE IF NOT EXISTS " + table + " (" +
                "oid VARCHAR(24) PRIMARY KEY, " +
                "channel VARCHAR(8) NOT NULL, " +
                "state VARCHAR(32) NOT NULL, " +
                "ref VARCHAR(40), " +
                "trace CHAR(32) NOT NULL, " +
                "created TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3), " +
                "changed TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)" +
                ")";
        db.execute(sql);
        tryCreateIndex("CREATE INDEX idx_" + table + "_time ON " + table + "(created)");
        tryCreateIndex("CREATE INDEX idx_" + table + "_trace ON " + table + "(trace)");
    }

    private void tryCreateIndex(String sql) {
        try {
            db.execute(sql);
        } catch (Exception ignored) {
            // Index already exists
        }
    }

    record Release(String sha, int timeout, boolean app, boolean web, boolean hold) {}

    synchronized Release running() throws Exception {
        Path pointer = Path.of(props.getReleasesDir(), service);
        if (!Files.isRegularFile(pointer)) {
            throw new IOException("Release pointer missing: " + pointer.toAbsolutePath());
        }
        String sha = Files.readString(pointer, StandardCharsets.UTF_8).trim();
        if (!sha.matches("[a-f0-9]{40}")) {
            throw new IOException("Invalid deployment sha: " + sha);
        }
        if (current == null || !current.sha.equals(sha)) {
            URL root = Path.of(props.getReleasesDir(), sha).toUri().toURL();
            try (URLClassLoader loader = new URLClassLoader(new URL[]{root}, null)) {
                Class<?> c = loader.loadClass("Policy");
                var issue = c.getMethod("autoIssue", String.class);
                current = new Release(
                        sha,
                        (int) c.getMethod("ticketReadTimeoutMs").invoke(null),
                        (boolean) issue.invoke(null, "APP"),
                        (boolean) issue.invoke(null, "WEB"),
                        (boolean) c.getMethod("holdConnectionDuringLookup").invoke(null)
                );
            }
        }
        return current;
    }

    public record Request(String id, String channel, int delay, String trace, String parent) {
        Request child(String span) {
            return new Request(id, channel, delay, trace, span);
        }
    }

    record Span(Request req, Release rev, String id, long start) {}

    Span start(Request q, String role) throws Exception {
        if (!role.equals(service) || q == null || q.id == null || !q.id.matches("HO[0-9]{12,20}")
                || q.channel == null || !Set.of("APP", "WEB").contains(q.channel)
                || q.delay < 100 || q.delay > 2000
                || q.trace == null || !q.trace.matches("[a-f0-9]{32}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return new Span(q, running(), UUID.randomUUID().toString().substring(0, 8), System.nanoTime());
    }

    synchronized void event(Span s, String name, String detail) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ts", System.currentTimeMillis());
        row.put("service", service);
        row.put("instance", instance);
        row.put("sha", s.rev.sha);
        row.put("order", s.req.id);
        row.put("trace", s.req.trace);
        row.put("span", s.id);
        row.put("parent", s.req.parent);
        row.put("event", name);
        row.put("ms", (System.nanoTime() - s.start) / 1_000_000L);
        row.put("detail", detail);
        try {
            Path p = Path.of(props.getLogsDir(), service + ".jsonl");
            if (Files.exists(p) && Files.size(p) > 8_388_608L) {
                Files.move(p, Path.of(p + ".1"), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(
                    p,
                    json.writeValueAsString(row) + "\n",
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    HttpResponse<String> post(String targetService, String path, Span s, int timeout) throws Exception {
        String url = props.resolveUrl(targetService) + path;
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeout))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(s.req.child(s.id))))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    void insert(Request q, String state, String number) {
        db.update("INSERT INTO " + table + "(oid,channel,state,ref,trace) VALUES (?,?,?,?,?)",
                q.id, q.channel, state, number, q.trace);
    }

    @PostMapping("/buy")
    public String buy(@RequestBody Request q) throws Exception {
        Span s = start(q, "order");
        insert(q, "CREATED", null);
        event(s, "CREATED", q.channel);
        HttpResponse<String> response = post("payment", "/pay", s, 9000);
        if (response.statusCode() != 200) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }
        return response.body();
    }

    @PostMapping("/pay")
    public String pay(@RequestBody Request q) throws Exception {
        Span s = start(q, "payment");
        insert(q, "SUCCESS", "P" + q.id);
        event(s, "CAPTURED", "CNY 880.00");
        HttpResponse<String> response = post("order", "/callback", s, 7000);
        if (response.statusCode() != 200) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }
        return response.body();
    }

    @PostMapping("/callback")
    public String callback(@RequestBody Request q) throws Exception {
        Span s = start(q, "order");
        if (db.update("UPDATE " + table + " SET state='PAID' WHERE oid=? AND state='CREATED' AND trace=?",
                q.id, q.trace) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        event(s, "PAID", q.channel);
        if (!(q.channel.equals("APP") ? s.rev.app : s.rev.web)) {
            event(s, "CHANNEL_SKIPPED", q.channel);
            return "PAID";
        }
        event(s, "ISSUE_SENT", "timeoutMs=" + s.rev.timeout);
        metrics.counter("ct.ticket.calls").increment();
        String state;
        String number = null;
        try {
            HttpResponse<String> result = post("ticket", "/issue", s, s.rev.timeout);
            if (result.statusCode() == 200) {
                state = "ISSUED";
                number = result.body();
            } else {
                metrics.counter("ct.ticket.errors").increment();
                state = "ISSUE_FAILED";
                event(s, "DOWNSTREAM_ERROR", "HTTP " + result.statusCode());
            }
        } catch (HttpTimeoutException e) {
            state = "ISSUE_UNKNOWN";
            event(s, "READ_TIMEOUT", "HttpTimeoutException");
        } catch (IOException e) {
            state = "ISSUE_UNKNOWN";
            event(s, "IO_ERROR", e.getClass().getSimpleName());
        }
        db.update("UPDATE " + table + " SET state=?,ref=? WHERE oid=?", state, number, q.id);
        event(s, "WRITEBACK", state);
        return state;
    }

    @PostMapping("/issue")
    public String issue(@RequestBody Request q) throws Exception {
        Span s = start(q, "ticket");
        event(s, "ISSUE_RECEIVED", q.channel);
        try {
            db.queryForObject("SELECT 1", Integer.class);
            Thread.sleep(q.delay);
            String ticket = "781" + q.id.substring(2);
            db.update("INSERT INTO " + table + "(oid,channel,state,ref,trace) VALUES (?,?,'ISSUED',?,?) " +
                            "ON DUPLICATE KEY UPDATE oid=oid",
                    q.id, q.channel, ticket, q.trace);
            event(s, "TICKET_SAVED", "issued");
            return ticket;
        } catch (DataAccessResourceFailureException e) {
            event(s, "CONNECTION_TIMEOUT", e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    void supplier(Span s) {
        event(s, "SUPPLIER_START", "transaction=" + s.rev.hold);
        try {
            Thread.sleep(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        event(s, "SUPPLIER_END", "transaction=" + s.rev.hold);
    }

    @PostMapping("/availability")
    public String availability(@RequestBody Request q) throws Exception {
        Span s = start(q, "ticket");
        tx.executeWithoutResult(t -> {
            db.queryForObject("SELECT 1", Integer.class);
            event(s, "SQL_DONE", "availability");
            if (s.rev.hold) {
                supplier(s);
            }
        });
        event(s, "TX_END", "availability");
        if (!s.rev.hold) {
            supplier(s);
        }
        return "OK";
    }

    @GetMapping("/version")
    public Map<String, String> version() throws Exception {
        return Map.of("sha", running().sha, "instance", instance, "service", service);
    }
}
