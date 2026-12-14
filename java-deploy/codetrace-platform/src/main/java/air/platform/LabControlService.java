package air.platform;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class LabControlService {
    private static final Logger log = LoggerFactory.getLogger(LabControlService.class);
    private static final List<String> SERVICES = List.of("order", "payment", "ticket");
    private static final Set<String> VALID_CASES = Set.of("NORMAL", "F1", "F2", "F3", "K1", "X1", "CONTROL");

    private final PlatformProperties props;
    private final StoreService store;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    private final Object guard = new Object();
    private final Object recordLock = new Object();
    private final AtomicBoolean stopSignal = new AtomicBoolean(false);
    private final AtomicInteger seq = new AtomicInteger(100);

    private volatile String currentCase = "NORMAL";
    private volatile boolean running = false;
    private volatile boolean seeding = false;
    private volatile int errors = 0;
    private List<Map<String, Object>> samples = new ArrayList<>();

    public LabControlService(PlatformProperties props, StoreService store) {
        this.props = props;
        this.store = store;
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("case", currentCase);
        out.put("running", running);
        out.put("seeding", seeding);
        out.put("errors", errors);
        synchronized (recordLock) {
            out.put("samples", new ArrayList<>(samples));
        }
        return out;
    }

    public Map<String, Object> trigger(String scenario) {
        if (!VALID_CASES.contains(scenario)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知场景");
        }
        synchronized (guard) {
            if (running || seeding) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "负载或样例初始化运行中，请先等待或复位");
            }
            switchCase(scenario);
            if ("F2".equals(scenario) || "CONTROL".equals(scenario)) {
                stopSignal.set(false);
                running = true;
                Thread.ofVirtual().name("ct-load-" + scenario).start(() -> runLoad(scenario));
            } else {
                buy(scenario, "APP");
                if ("NORMAL".equals(scenario) || "F3".equals(scenario)) {
                    buy(scenario, "WEB");
                }
                if ("F1".equals(scenario) || "K1".equals(scenario) || "X1".equals(scenario)) {
                    sleepQuietly(1000);
                }
            }
            return status();
        }
    }

    public Map<String, Object> reset() {
        synchronized (guard) {
            stopSignal.set(true);
            for (int i = 0; i < 120; i++) {
                if (!running) break;
                sleepQuietly(100);
            }
            if (running) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "等待在途请求结束");
            }
            switchCase("NORMAL");
            return status();
        }
    }

    /**
     * One-click demo seed equivalent to `make demo-seed`:
     * Runs NORMAL -> F1 (approve & index) -> K1 -> F3 -> X1 and resets to NORMAL.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> seed() {
        synchronized (guard) {
            if (running || seeding) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "负载或样例初始化运行中，请稍候");
            }
            seeding = true;
        }
        List<Map<String, Object>> results = new ArrayList<>();
        try {
            List<String[]> plan = List.of(
                    new String[]{"NORMAL", "normal"},
                    new String[]{"F1", "timeout"},
                    new String[]{"K1", "timeout"},
                    new String[]{"F3", "skip"},
                    new String[]{"X1", "slow"}
            );
            for (String[] step : plan) {
                String scenario = step[0];
                String expected = step[1];
                Map<String, Object> sample;
                synchronized (guard) {
                    switchCase(scenario);
                    sample = buy(scenario, "APP");
                    if ("NORMAL".equals(scenario) || "F3".equals(scenario)) {
                        buy(scenario, "WEB");
                    }
                    if ("F1".equals(scenario) || "K1".equals(scenario) || "X1".equals(scenario)) {
                        sleepQuietly(1000);
                    }
                }
                String oid = String.valueOf(sample.get("id"));
                long tid = store.enqueueTask("订单 " + oid + " 已扣款，为什么没看到票号？", oid, null, null, "full");
                Map<String, Object> task = waitForTask(tid, 65_000L);
                Map<String, Object> report = (Map<String, Object>) task.get("report");
                String cause = report == null ? "unknown" : String.valueOf(report.get("cause"));

                if ("F1".equals(scenario) && expected.equals(cause) && report != null) {
                    DiagnoseService.Label label = DiagnoseService.LABELS.get(cause);
                    Map<String, String> cardData = Map.of(
                            "cause", cause,
                            "title", label.title(),
                            "symptom", String.valueOf(report.get("symptom")),
                            "path", String.valueOf(report.get("path")),
                            "exclusions", label.exclusions()
                    );
                    Long cardId = store.reviseCard(tid, oid, cardData, "初始化样例自动复核", null);
                    if (cardId != null) {
                        waitForCardReady(cardId, 15_000L);
                    }
                }

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("scenario", scenario);
                item.put("oid", oid);
                item.put("diagnosis", tid);
                item.put("cause", cause);
                item.put("expected", expected);
                item.put("matched", expected.equals(cause));
                item.put("elapsed", report == null ? 0 : report.get("ms"));
                results.add(item);
            }
            return Map.of("ok", true, "samples", results);
        } finally {
            try {
                synchronized (guard) {
                    switchCase("NORMAL");
                }
            } catch (Exception ex) {
                log.warn("Failed to reset after seed: {}", ex.getMessage());
            }
            seeding = false;
        }
    }

    private Map<String, Object> waitForTask(long tid, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            Map<String, Object> t = store.getTask(tid);
            if (t != null && t.get("report") != null) {
                return t;
            }
            sleepQuietly(250);
        }
        throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "样例诊断超时: #" + tid);
    }

    private void waitForCardReady(long cardId, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            boolean ready = store.listCards(20).stream().anyMatch(c ->
                    ((Number) c.get("id")).longValue() == cardId && "ready".equals(c.get("state")));
            if (ready) {
                return;
            }
            sleepQuietly(250);
        }
    }

    private void switchCase(String name) {
        if ("K1".equals(name) && !"F1".equals(currentCase) && !"K1".equals(currentCase)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先运行 F1");
        }
        Map<String, String> targets = deploy(name);
        for (String svc : SERVICES) {
            String targetSha = targets.get(svc);
            boolean synced = false;
            for (int i = 0; i < 30; i++) {
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(props.resolveLabUrl(svc) + "/version"))
                            .timeout(Duration.ofSeconds(1))
                            .GET()
                            .build();
                    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() == 200) {
                        Map<String, String> v = mapper.readValue(resp.body(), new TypeReference<>() {});
                        if (targetSha.equals(v.get("sha"))) {
                            synced = true;
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
                sleepQuietly(100);
            }
            if (!synced) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, svc + " 版本尚未生效，请确认业务服务已启动");
            }
        }
        currentCase = name;
        errors = 0;
        synchronized (recordLock) {
            samples = new ArrayList<>();
        }
    }

    private Map<String, String> deploy(String scenario) {
        try {
            Path versionsFile = Path.of(props.getDataDir(), "versions.json");
            Map<String, String> ids = mapper.readValue(
                    Files.readString(versionsFile, StandardCharsets.UTF_8),
                    new TypeReference<>() {}
            );
            Map<String, String> targets = new LinkedHashMap<>();
            for (String svc : SERVICES) {
                targets.put(svc, ids.get("NORMAL"));
            }
            if ("F1".equals(scenario) || "K1".equals(scenario) || "F3".equals(scenario)) {
                targets.put("order", ids.get("K1".equals(scenario) ? "F1" : scenario));
            }
            if ("F2".equals(scenario)) {
                targets.put("ticket", ids.get("F2"));
            }
            Path releasesDir = Path.of(props.getDataDir(), "releases");
            Files.createDirectories(releasesDir);
            for (Map.Entry<String, String> e : targets.entrySet()) {
                Path pointer = releasesDir.resolve(e.getKey());
                if (Files.isRegularFile(pointer)
                        && Files.readString(pointer, StandardCharsets.UTF_8).trim().equals(e.getValue())) {
                    continue;
                }
                Path temp = releasesDir.resolve(e.getKey() + ".next");
                Files.writeString(temp, e.getValue(), StandardCharsets.UTF_8);
                Files.move(temp, pointer, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            return targets;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "切换版本失败: " + e.getMessage());
        }
    }

    private Map<String, Object> send(String url, String channel, int delay) {
        String id = "HO" + System.currentTimeMillis() + String.format("%03d", Math.floorMod(seq.incrementAndGet(), 1000));
        String trace = UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> body = Map.of(
                "id", id,
                "trace", trace,
                "parent", "root",
                "channel", channel,
                "delay", delay
        );
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new RuntimeException("HTTP " + resp.statusCode());
            }
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("id", id);
            res.put("channel", channel);
            res.put("state", resp.body());
            res.put("trace", trace);
            return res;
        } catch (Exception e) {
            throw new RuntimeException("请求业务服务失败: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> buy(String scenario, String channel) {
        Map<String, Object> sample = send(
                props.resolveLabUrl("order") + "/buy",
                channel,
                "X1".equals(scenario) ? 1800 : 500
        );
        synchronized (recordLock) {
            try {
                Path history = Path.of(props.getDataDir(), "samples.jsonl");
                Files.createDirectories(history.getParent());
                Map<String, Object> line = new LinkedHashMap<>(sample);
                line.put("scenario", scenario);
                Files.writeString(history, mapper.writeValueAsString(line) + "\n",
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
            }
            List<Map<String, Object>> next = new ArrayList<>();
            next.add(sample);
            for (int i = 0; i < Math.min(9, samples.size()); i++) {
                next.add(samples.get(i));
            }
            samples = next;
        }
        return sample;
    }

    private void runLoad(String scenario) {
        ExecutorService pool = Executors.newFixedThreadPool(24);
        try {
            for (int i = 0; i < 4; i++) {
                pool.submit(() -> {
                    while (!stopSignal.get()) {
                        try {
                            send(props.resolveLabUrl("ticket") + "/availability", "APP", 500);
                        } catch (Exception e) {
                            errors++;
                            sleepQuietly(200);
                        }
                    }
                });
            }
            sleepInterruptible(350);
            for (int i = 0; i < 360; i++) {
                if (stopSignal.get()) break;
                pool.submit(() -> {
                    try {
                        buy(scenario, "APP");
                    } catch (Exception e) {
                        errors++;
                    }
                });
                sleepInterruptible(125);
            }
            stopSignal.set(true);
            pool.shutdown();
            pool.awaitTermination(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            stopSignal.set(true);
            pool.shutdownNow();
            running = false;
        }
    }

    private void sleepInterruptible(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!stopSignal.get() && System.currentTimeMillis() < end) {
            sleepQuietly(Math.min(50, end - System.currentTimeMillis()));
        }
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
