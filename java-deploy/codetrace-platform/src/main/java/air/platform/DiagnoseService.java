package air.platform;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Service
public class DiagnoseService {
    private static final Logger log = LoggerFactory.getLogger(DiagnoseService.class);
    private static final List<String> TOOLS = List.of("getTrace", "getDeployments", "getCodeDiff", "queryMetrics", "searchLogs");
    private static final Pattern SHA_PATTERN = Pattern.compile("[a-f0-9]{40}");
    private static final Pattern FOCUS_IMPACT = Pattern.compile("多少|几笔|影响|范围");
    private static final Pattern FOCUS_DUP = Pattern.compile("再出|补出|重复|重新出");
    private static final Set<String> KEY_EVENTS = Set.of(
            "READ_TIMEOUT", "ISSUE_SENT", "TICKET_SAVED", "CHANNEL_SKIPPED", "CONNECTION_TIMEOUT", "DOWNSTREAM_ERROR"
    );

    public record Label(String title, String action, String exclusions) {}

    public static final Map<String, Label> LABELS = new LinkedHashMap<>();
    static {
        LABELS.put("timeout", new Label("订单等待时间缩短，出票成功但未回写", "核对已有票号，检查订单端读取超时配置并对账。", "未发起请求、供应商变慢或未取得连接"));
        LABELS.put("slow", new Label("出票处理变慢，订单等待超时", "核查供应商耗时、票号与回写，核对存量订单。", "调用方超时配置变化或未发起请求"));
        LABELS.put("skip", new Label("渠道分支跳过自动出票", "由订单团队核对渠道规则、支付流水及后续处理。", "存在出票请求或票号"));
        LABELS.put("pool", new Label("出票连接池争用，事务持有连接等待供应商", "请出票团队核实事务边界和连接占用，核对受影响订单。", "无连接等待或事务已在远程调用前结束"));
        LABELS.put("normal", new Label("支付和出票记录一致", "本次无需补偿。", "票号不一致"));
        LABELS.put("unknown", new Label("证据不足，需进一步核实", "检查支付、出票方记录、完整链路和实际运行版本。", "缺少现场证据"));
    }

    private final StoreService store;
    private final TraceLogService traceLogs;
    private final MetricsAlertService metricsService;
    private final PlatformProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService searchPool = Executors.newFixedThreadPool(2);
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final List<Thread> workers = new ArrayList<>();

    public DiagnoseService(StoreService store, TraceLogService traceLogs,
                           MetricsAlertService metricsService, PlatformProperties props) {
        this.store = store;
        this.traceLogs = traceLogs;
        this.metricsService = metricsService;
        this.props = props;
    }

    @PostConstruct
    public void startWorkers() {
        startLoop("ct-worker-1", 120, this::workOnce);
        startLoop("ct-worker-2", 120, this::workOnce);
        startLoop("ct-indexer", 400, store::indexPendingCards);
        startLoop("ct-outbox", 800, store::dispatchOutbox);
    }

    private void startLoop(String name, long delayMs, Runnable fn) {
        Thread t = Thread.ofVirtual().name(name).start(() -> {
            while (running.get()) {
                try {
                    fn.run();
                } catch (Exception ex) {
                    log.warn("Background loop {} error: {}", name, ex.getMessage());
                }
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });
        workers.add(t);
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        for (Thread t : workers) {
            t.interrupt();
        }
        searchPool.shutdownNow();
    }

    private void workOnce() {
        Map<String, Object> task = store.claimNextQueuedTask();
        if (task == null) {
            return;
        }
        long id = ((Number) task.get("id")).longValue();
        double created = ((Number) task.get("created")).doubleValue();
        Map<String, Object> report;
        String state;
        try {
            report = investigate(task);
            state = "complete";
        } catch (Exception ex) {
            log.error("Investigation failed for task {}", id, ex);
            report = new LinkedHashMap<>();
            report.put("title", "调查中断，请重试");
            report.put("cause", "unknown");
            report.put("action", "先核对业务记录，暂勿重复出票。");
            report.put("notes", List.of(ex.getClass().getSimpleName()));
            report.put("evidence", List.of());
            report.put("trace", List.of());
            report.put("cards", List.of());
            report.put("mode", "降级");
            state = "failed";
        }
        long ms = Math.round((store.nowSec() - created) * 1000.0);
        report.put("ms", ms);
        if (ms > 60000L) {
            state = "expired";
        }
        store.finishTask(id, state, store.dump(report));

        Object incObj = task.get("incident");
        if (incObj != null) {
            long incId = ((Number) incObj).longValue();
            List<Map<String, Object>> alerts = store.alertsForIncident(incId);
            StringBuilder summary = new StringBuilder();
            summary.append(report.get("title")).append("\n")
                    .append(report.get("action")).append("\n")
                    .append("关联 ").append(alerts).append("\n");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> evList = (List<Map<String, Object>>) report.getOrDefault("evidence", List.of());
            for (Map<String, Object> ev : evList) {
                String src = String.valueOf(ev.get("source"));
                if ("同状态订单".equals(src) || "Prometheus".equals(src)) {
                    summary.append(ev.get("id")).append(" ").append(ev.get("text")).append("\n");
                }
            }
            store.notifyIncident(incId, "首报", summary.toString().trim());
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> investigate(Map<String, Object> task) {
        long tid = ((Number) task.get("id")).longValue();
        String oid = String.valueOf(task.get("oid"));
        double created = ((Number) task.get("created")).doubleValue();
        double deadline = created + 60.0;
        String mode = String.valueOf(task.getOrDefault("mode", "full"));
        String question = String.valueOf(task.getOrDefault("question", ""));

        List<String> notes = new ArrayList<>();
        List<Map<String, Object>> evidence = new ArrayList<>();
        List<String> used = new ArrayList<>();
        List<Map<String, Object>> usage = new ArrayList<>();
        boolean ai = props.getLlm().isEnabled() && !"rules".equals(mode);
        if (!ai) {
            notes.add("规则模式 · 未启用外部模型");
        }

        List<Map<String, Object>> data = runStep(tid, deadline, notes, used, "queryOrder",
                () -> store.orders(oid, 40), List.of());
        if (data == null || data.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("title", "未找到可用记录");
            empty.put("action", "请核实订单号、数据源及权限。暂勿重复出票。");
            empty.put("cause", "unknown");
            empty.put("notes", notes);
            empty.put("evidence", List.of());
            empty.put("trace", List.of());
            empty.put("cards", List.of());
            empty.put("usage", List.of());
            empty.put("mode", "规则");
            return empty;
        }

        Map<String, Object> row = data.get(0);
        String channel = String.valueOf(row.get("channel"));
        String payment = row.get("payment") == null ? null : String.valueOf(row.get("payment"));
        String state = String.valueOf(row.get("state"));
        String number = row.get("number") == null ? null : String.valueOf(row.get("number"));
        String masked = row.get("masked") == null ? null : String.valueOf(row.get("masked"));
        long rowTs = ((Number) row.get("ts")).longValue();

        addEvidence(evidence, "MySQL · 业务视图",
                channel + " · 支付 " + (payment != null ? payment : "无记录") +
                        " · 订单 " + state + " · 出票侧 " + (number != null ? number : "未见票号"));

        StringBuilder symptomBuilder = new StringBuilder();
        symptomBuilder.append("SUCCESS".equals(payment) ? "支付成功" : "支付待核实")
                .append(" 订单").append(state).append(" ");
        if (!"ISSUED".equals(state)) {
            symptomBuilder.append("已扣款页面无票号 ");
        }
        symptomBuilder.append(number != null ? "出票方已出票" : "出票记录待核对");
        String symptom = symptomBuilder.toString();

        List<Map<String, Object>> cards = new ArrayList<>();
        if ("full".equals(mode)) {
            List<Map<String, Object>> found = runStep(tid, deadline, notes, used, "searchKnowledge", () -> {
                try {
                    Future<List<Map<String, Object>>> f = searchPool.submit(() -> store.searchCards(symptom, oid));
                    return f.get(1500, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, List.of());
            if (found != null) {
                cards = new ArrayList<>(found);
            }
        }

        List<Map<String, Object>> events = runStep(tid, deadline, notes, used, "getTrace",
                () -> traceLogs.traceOf(row), List.of());
        Map<String, Map<String, Object>> eventByName = new HashMap<>();
        for (Map<String, Object> e : events) {
            String evName = String.valueOf(e.get("event"));
            eventByName.put(evName, e);
            if (KEY_EVENTS.contains(evName)) {
                addEvidence(evidence, "Trace · " + e.get("service"),
                        evName + " · " + e.get("detail") + " · 当前调用 " + e.get("ms") + " ms · " + e.get("span"));
            }
        }

        boolean isPool = eventByName.containsKey("CONNECTION_TIMEOUT") || "ISSUE_FAILED".equals(state);
        String service = isPool ? "ticket" : "order";
        List<String> possible = new ArrayList<>();
        if (!"ISSUED".equals(state)) {
            possible.add("getDeployments");
            possible.add("getCodeDiff");
        }
        if (isPool) {
            possible.add("searchLogs");
            possible.add("queryMetrics");
        }
        if (!cards.isEmpty() && ((Number) cards.get(0).get("score")).doubleValue() >= 0.65) {
            List<String> priority = Arrays.asList(String.valueOf(cards.get(0).get("path")).split(","));
            possible.sort(Comparator.comparingInt(t -> {
                int idx = priority.indexOf(t);
                return idx >= 0 ? idx : 100;
            }));
        }

        String focus = FOCUS_IMPACT.matcher(question).find() ? "影响范围"
                : (FOCUS_DUP.matcher(question).find() ? "重复出票风险" : "原因定位");
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("focus", focus);
        facts.put("payment", payment);
        facts.put("state", state);
        facts.put("ticket", number != null);
        List<List<Object>> compactEvents = new ArrayList<>();
        for (int i = 0; i < Math.min(18, events.size()); i++) {
            Map<String, Object> e = events.get(i);
            compactEvents.add(List.of(e.get("event"), e.get("ms")));
        }
        facts.put("events", compactEvents);
        facts.put("channel", channel);
        if (!cards.isEmpty()) {
            List<Map<String, Object>> refs = new ArrayList<>();
            for (Map<String, Object> c : cards) {
                if (((Number) c.get("score")).doubleValue() >= 0.65) {
                    List<String> checks = new ArrayList<>();
                    for (String p : String.valueOf(c.get("path")).split(",")) {
                        if (TOOLS.contains(p)) checks.add(p);
                    }
                    refs.add(Map.of("check", checks, "exclude", c.get("exclusions")));
                }
            }
            if (!refs.isEmpty()) {
                facts.put("references", refs);
            }
        }

        if (ai && !possible.isEmpty()) {
            Map<String, Object> planReq = new LinkedHashMap<>(facts);
            planReq.put("allowed", possible);
            planReq.put("request", "排列最有辨别力的取证顺序，格式 {\"tools\":[\"工具名\"]}");
            double budget = Math.min(8.0, deadline - store.nowSec() - 1.0);
            LlmResult plan = runStep(tid, deadline, notes, used, "model.plan",
                    () -> callModel(planReq, budget), null);
            final List<String> allowedNow = possible;
            if (plan != null && plan.content.get("tools") instanceof List<?> suggested
                    && suggested.stream().allMatch(t -> t instanceof String s && allowedNow.contains(s))) {
                usage.add(plan.usage);
                Set<String> reordered = new LinkedHashSet<>();
                for (Object s : suggested) {
                    reordered.add(String.valueOf(s));
                }
                reordered.addAll(allowedNow);
                possible = new ArrayList<>(reordered);
            } else {
                ai = false;
                notes.add("计划无效或模型不可用，继续规则查证");
            }
        }

        if (possible.contains("getCodeDiff") && possible.contains("getDeployments")
                && possible.indexOf("getCodeDiff") < possible.indexOf("getDeployments")) {
            possible.remove("getDeployments");
            possible.add(possible.indexOf("getCodeDiff"), "getDeployments");
        }

        String diff = null;
        Map<String, Object> deployment = new LinkedHashMap<>();
        Map<String, List<List<Number>>> series = new LinkedHashMap<>();
        List<Map<String, Object>> peers = new ArrayList<>();

        for (String tool : possible) {
            if (store.nowSec() > deadline - 10.0) {
                notes.add("剩余时间不足，停止扩展调查");
                break;
            }
            if ("getDeployments".equals(tool)) {
                Map<String, Object> dep = runStep(tid, deadline, notes, used, tool, () -> {
                    Set<String> revs = new HashSet<>();
                    String foundSha = null;
                    String foundInst = null;
                    for (Map<String, Object> r : events) {
                        String sha = String.valueOf(r.getOrDefault("sha", ""));
                        if (service.equals(r.get("service")) && SHA_PATTERN.matcher(sha).matches()) {
                            String inst = String.valueOf(r.getOrDefault("instance", ""));
                            revs.add(sha + "|" + inst);
                            foundSha = sha;
                            foundInst = inst;
                        }
                    }
                    if (revs.size() != 1) {
                        throw new IllegalStateException("无法唯一核对运行版本");
                    }
                    try {
                        Path evFile = traceLogs.evidenceDir().resolve(foundSha + ".json");
                        Map<String, Object> obj = mapper.readValue(Files.readString(evFile, StandardCharsets.UTF_8),
                                new TypeReference<>() {});
                        if (!foundSha.equals(obj.get("sha"))) {
                            throw new IllegalStateException("版本不符");
                        }
                        Map<String, Object> res = new LinkedHashMap<>(obj);
                        res.put("service", service);
                        res.put("instance", foundInst);
                        return res;
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, Map.of());
                if (dep != null && !dep.isEmpty()) {
                    deployment = dep;
                    String baseSha = String.valueOf(dep.get("base"));
                    String curSha = String.valueOf(dep.get("sha"));
                    addEvidence(evidence, "运行版本",
                            service + " · " + dep.get("instance") + " · " +
                                    baseSha.substring(0, Math.min(9, baseSha.length())) + " → " +
                                    curSha.substring(0, Math.min(9, curSha.length())));
                }
            } else if ("getCodeDiff".equals(tool) && !deployment.isEmpty()) {
                final String dText = String.valueOf(deployment.getOrDefault("diff", ""));
                diff = runStep(tid, deadline, notes, used, tool, () -> dText, null);
                addEvidence(evidence, "Policy.java", (diff == null || diff.isBlank()) ? "基线版本，未发现策略变更" : diff);
            } else if ("searchLogs".equals(tool)) {
                peers = runStep(tid, deadline, notes, used, tool,
                        () -> traceLogs.logs("ticket", rowTs - 4000L, rowTs + 4500L, null), List.of());
                List<Map<String, Object>> held = new ArrayList<>();
                for (Map<String, Object> e : peers) {
                    if ("SUPPLIER_START".equals(e.get("event")) && "transaction=true".equals(e.get("detail"))) {
                        held.add(e);
                    }
                }
                if (!held.isEmpty()) {
                    addEvidence(evidence, "出票日志",
                            "附近 " + held.size() + " 次供应商等待发生在事务内，样例 Span " + held.get(0).get("span"));
                }
            } else if ("queryMetrics".equals(tool)) {
                series = runStep(tid, deadline, notes, used, tool,
                        () -> metricsService.queryMetrics(rowTs / 1000.0), Map.of());
                List<List<Number>> pendingSeries = series.getOrDefault("pending", List.of());
                if (!pendingSeries.isEmpty()) {
                    double maxPending = pendingSeries.stream().mapToDouble(p -> p.get(1).doubleValue()).max().orElse(0.0);
                    double maxActive = series.getOrDefault("active", List.of()).stream()
                            .mapToDouble(p -> p.get(1).doubleValue()).max().orElse(0.0);
                    addEvidence(evidence, "Prometheus",
                            "连接等待峰值 " + maxPending + " · 活跃连接峰值 " + maxActive);
                }
            }
        }

        String cause = classify(payment, state, channel, masked, number, rowTs, eventByName, diff, peers, series);
        Label label = LABELS.get(cause);
        String title = label.title();
        String action = label.action();
        String exclusions = label.exclusions();

        for (Map<String, Object> card : cards) {
            double score = ((Number) card.get("score")).doubleValue();
            boolean valid = cause.equals(card.get("cause")) && !"unknown".equals(cause) && score >= 0.65;
            card.put("verdict", valid ? "路径已核验" : "当前证据不支持沿用");
        }

        Long impact = runStep(tid, deadline, notes, used, "impact",
                () -> store.countImpact(rowTs - 60000L, rowTs + 60000L, state), null);
        if (impact != null) {
            addEvidence(evidence, "同状态订单",
                    "前后各 60 秒内已产生 " + impact + " 笔，按订单去重，同状态不代表同一根因");
            if ("影响范围".equals(focus)) {
                action = "前后各 60 秒内共 " + impact + " 笔同状态订单，需逐笔确认原因。" + action;
            }
        }

        if (ai) {
            Map<String, Object> verifyReq = new LinkedHashMap<>(facts);
            verifyReq.put("version_changed", diff != null && !diff.isBlank());
            verifyReq.put("transaction_wait", peers.stream().anyMatch(r -> "transaction=true".equals(r.get("detail"))));
            Map<String, String> candidates = new LinkedHashMap<>();
            LABELS.forEach((k, v) -> candidates.put(k, v.title()));
            verifyReq.put("candidates", candidates);
            verifyReq.put("request", "按现场证据独立选择最可能原因，格式 {\"cause\":\"候选键\"}");
            double budget = Math.min(9.0, deadline - store.nowSec() - 1.0);
            LlmResult verify = runStep(tid, deadline, notes, used, "model.verify",
                    () -> callModel(verifyReq, budget), null);
            if (verify != null && verify.content.get("cause") instanceof String modelCause
                    && LABELS.containsKey(modelCause)) {
                usage.add(verify.usage);
                if (!modelCause.equals(cause)) {
                    notes.add("模型候选与证据校验结果有分歧，请人工复核。模型候选为" + LABELS.get(modelCause).title());
                }
            } else {
                ai = false;
                notes.add("模型不可用或响应无效，展示规则结果");
            }
        }

        List<String> usedTools = new ArrayList<>();
        for (String u : used) {
            if (TOOLS.contains(u)) {
                usedTools.add(u);
            }
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("title", title);
        report.put("cause", cause);
        report.put("action", "请勿直接重复出票。" + action);
        report.put("exclusions", exclusions);
        report.put("symptom", symptom);
        report.put("owner", TraceLogService.TOPOLOGY.get(service).get("owner"));
        report.put("service", service);
        report.put("notes", notes);
        report.put("order", row);
        report.put("trace", events);
        report.put("evidence", evidence);
        report.put("metrics", series);
        report.put("release", deployment);
        report.put("cards", cards);
        report.put("usage", usage);
        report.put("mode", ai ? props.getLlm().effectiveModel() : "规则");
        report.put("path", String.join(",", usedTools));
        return report;
    }

    private String classify(String payment, String state, String channel, String masked, String number, long rowTs,
                            Map<String, Map<String, Object>> names, String diff,
                            List<Map<String, Object>> peers, Map<String, List<List<Number>>> series) {
        if (!"SUCCESS".equals(payment)) {
            return "unknown";
        }
        if ("ISSUED".equals(state) && number != null && number.equals(masked)) {
            return "normal";
        }
        String safeDiff = diff == null ? "" : diff;
        if (names.containsKey("CHANNEL_SKIPPED") && !names.containsKey("ISSUE_SENT")
                && number == null && "APP".equals(channel)
                && safeDiff.contains("-        return channel")
                && safeDiff.contains("+        return channel.equals(\"WEB\");")) {
            return "skip";
        }
        Map<String, Object> sent = names.get("ISSUE_SENT");
        Map<String, Object> received = names.get("ISSUE_RECEIVED");
        if (sent == null || received == null || !String.valueOf(sent.get("span")).equals(String.valueOf(received.get("parent")))) {
            return "unknown";
        }
        if (names.containsKey("READ_TIMEOUT") && names.containsKey("TICKET_SAVED") && number != null) {
            Map<String, Object> saved = names.get("TICKET_SAVED");
            long savedTs = ((Number) saved.get("ts")).longValue();
            long readTimeoutTs = ((Number) names.get("READ_TIMEOUT").get("ts")).longValue();
            if (savedTs <= readTimeoutTs) {
                return "unknown";
            }
            long savedMs = ((Number) saved.get("ms")).longValue();
            String sentDetail = String.valueOf(sent.get("detail"));
            if ("timeoutMs=200".equals(sentDetail) && safeDiff.contains("+        return 200;") && savedMs < 1200) {
                return "timeout";
            }
            if ("timeoutMs=1200".equals(sentDetail) && savedMs > 1200 && safeDiff.isEmpty()) {
                return "slow";
            }
        }
        if (names.containsKey("CONNECTION_TIMEOUT") && names.containsKey("DOWNSTREAM_ERROR")
                && safeDiff.contains("+        return true;")) {
            long recTs = ((Number) received.get("ts")).longValue();
            String recSha = String.valueOf(received.get("sha"));
            boolean held = peers.stream().anyMatch(r ->
                    "SUPPLIER_START".equals(r.get("event"))
                            && "transaction=true".equals(r.get("detail"))
                            && recSha.equals(r.get("sha"))
                            && recTs - ((Number) r.get("ts")).longValue() >= 0
                            && recTs - ((Number) r.get("ts")).longValue() < 3100
            );
            boolean pending = series.getOrDefault("pending", List.of()).stream().anyMatch(pt ->
                    pt.get(1).doubleValue() > 0 && Math.abs(pt.get(0).doubleValue() - rowTs / 1000.0) < 15.0
            );
            if (held && pending) {
                return "pool";
            }
        }
        return "unknown";
    }

    private record LlmResult(Map<String, Object> content, Map<String, Object> usage) {}

    @SuppressWarnings("unchecked")
    private LlmResult callModel(Map<String, Object> data, double seconds) {
        if (seconds < 1.0) {
            throw new IllegalStateException("LLM timeout budget exhausted");
        }
        String url = props.getLlm().effectiveUrl();
        String model = props.getLlm().effectiveModel();
        String apiKey = props.getLlm().effectiveKey();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0);
        body.put("max_tokens", 350);
        body.put("messages", List.of(
                Map.of("role", "system", "content", "你是航空工单诊断员。只返回 JSON。根据当前事实选择能区分原因的工具，或提交有依据的判断。不得提供操作命令。"),
                Map.of("role", "user", "content", store.dump(data))
        ));
        if (url.startsWith("https://api.deepseek.com/")) {
            body.put("thinking", Map.of("type", "disabled"));
            body.put("response_format", Map.of("type", "json_object"));
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(Math.max(1500L, (long) (seconds * 1000))))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(store.dump(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            Map<String, Object> root = mapper.readValue(resp.body(), new TypeReference<>() {});
            List<Map<String, Object>> choices = (List<Map<String, Object>>) root.get("choices");
            Map<String, Object> msg = (Map<String, Object>) choices.get(0).get("message");
            String raw = String.valueOf(msg.get("content")).trim();
            if (raw.startsWith("```json")) {
                raw = raw.substring(7);
            } else if (raw.startsWith("```")) {
                raw = raw.substring(3);
            }
            if (raw.endsWith("```")) {
                raw = raw.substring(0, raw.length() - 3);
            }
            Map<String, Object> parsed = mapper.readValue(raw.trim(), new TypeReference<>() {});
            Map<String, Object> usageMap = (Map<String, Object>) root.getOrDefault("usage", Map.of());
            return new LlmResult(parsed, usageMap);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private <T> T runStep(long tid, double deadline, List<String> notes, List<String> used,
                          String name, Supplier<T> fn, T fallback) {
        double start = store.nowSec();
        if (start >= deadline - 1.0) {
            throw new RuntimeException("调查超过时限");
        }
        String detail = "完成";
        try {
            T result = fn.get();
            if (result == null || (result instanceof List<?> l && l.isEmpty())) {
                detail = "无记录";
            }
            return result;
        } catch (Exception err) {
            Throwable cause = err.getCause() != null ? err.getCause() : err;
            detail = "不可用 · " + cause.getClass().getSimpleName();
            notes.add(name + " " + detail);
            return fallback;
        } finally {
            int ms = (int) Math.round(1000.0 * (store.nowSec() - start));
            store.addStep(tid, start, name, ms, detail);
            used.add(name);
        }
    }

    private static void addEvidence(List<Map<String, Object>> evidence, String source, String text) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", String.format("E%02d", evidence.size() + 1));
        item.put("source", source);
        item.put("text", text);
        evidence.add(item);
    }
}
