package air.platform;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api")
public class PlatformController {
    private static final Pattern ORDER_ID = Pattern.compile("(?<![A-Z0-9])HO[0-9]{12,20}(?![0-9])");
    private static final Pattern CARD_PII = Pattern.compile("HO\\d+|\\d{7,}|@", Pattern.CASE_INSENSITIVE);
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,120}\\.[A-Za-z]{2,16}$");
    private static final Set<String> VALID_MODES = Set.of("full", "ai", "rules");
    private static final Set<String> VALID_ACTIONS = Set.of("approve", "withdraw", "correct", "retry");
    private static final Set<String> VALID_CAUSES = Set.of("timeout", "skip", "pool", "slow");

    private final StoreService store;
    private final IncidentService incidentService;
    private final EmbeddingService embedding;
    private final PlatformProperties props;

    public PlatformController(StoreService store, IncidentService incidentService,
                              EmbeddingService embedding, PlatformProperties props) {
        this.store = store;
        this.incidentService = incidentService;
        this.embedding = embedding;
        this.props = props;
    }

    public record QuestionReq(String question, Long parent, String mode) {}
    public record ReviewReq(String reviewer, String action, String title, String cause) {}
    public record QueryReq(String text) {}
    public record SubscriptionReq(String recipient, Boolean enabled) {}

    @PostMapping("/diagnoses")
    public ResponseEntity<Map<String, Object>> ask(@RequestBody QuestionReq q) {
        if (q == null || q.question == null || q.question.isBlank() || q.question.length() > 400) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "请输入有效工单问题");
        }
        String mode = (q.mode == null || q.mode.isBlank()) ? "full" : q.mode;
        if (!VALID_MODES.contains(mode)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "不支持的诊断模式");
        }
        Set<String> ids = new HashSet<>();
        Matcher m = ORDER_ID.matcher(q.question.toUpperCase());
        while (m.find()) {
            ids.add(m.group());
        }
        if (ids.isEmpty() && q.parent != null) {
            Map<String, Object> parentTask = store.getTask(q.parent);
            if (parentTask == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "记录不存在");
            }
            ids.add(String.valueOf(parentTask.get("oid")));
        }
        if (ids.size() != 1) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "请提供一个完整的 HO 订单号");
        }
        long id = store.enqueueTask(q.question, ids.iterator().next(), q.parent, null, mode);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("id", id));
    }

    @GetMapping("/diagnoses/{tid}")
    public Map<String, Object> getTask(@PathVariable long tid) {
        Map<String, Object> task = store.getTask(tid);
        if (task == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "记录不存在");
        }
        return task;
    }

    @GetMapping(value = "/diagnoses/{tid}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable long tid,
                             @RequestHeader(value = "Last-Event-ID", required = false, defaultValue = "0") long startId) {
        SseEmitter emitter = new SseEmitter(70_000L);
        Thread.ofVirtual().name("ct-sse-" + tid).start(() -> {
            long last = startId;
            try {
                while (true) {
                    Map<String, Object> obj = store.getTask(tid);
                    if (obj == null) {
                        emitter.complete();
                        return;
                    }
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> steps = (List<Map<String, Object>>) obj.getOrDefault("steps", List.of());
                    for (Map<String, Object> step : steps) {
                        long sid = ((Number) step.get("id")).longValue();
                        if (sid > last) {
                            last = sid;
                            emitter.send(SseEmitter.event().id(String.valueOf(last)).data(store.dump(step)));
                        }
                    }
                    if (obj.get("report") != null) {
                        emitter.send(SseEmitter.event().name("done").data("{}"));
                        emitter.complete();
                        return;
                    }
                    Thread.sleep(400);
                }
            } catch (Exception e) {
                emitter.complete();
            }
        });
        return emitter;
    }

    @PostMapping("/alerts/webhook")
    @SuppressWarnings("unchecked")
    public Map<String, Object> alertsWebhook(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody Map<String, Object> payload) {
        String expected = "Bearer " + props.getWebhookToken();
        if (!expected.equals(auth)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "告警来源不符");
        }
        List<Map<String, Object>> alerts = (List<Map<String, Object>>) payload.getOrDefault("alerts", List.of());
        incidentService.processAlerts(alerts);
        return Map.of("ok", true);
    }

    @GetMapping("/incidents/{n}")
    public Map<String, Object> getIncident(@PathVariable long n) {
        Map<String, Object> inc = store.getIncident(n);
        if (inc == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "记录不存在");
        }
        return inc;
    }

    @PostMapping("/incidents/{n}/review")
    public Map<String, Object> reviewIncident(@PathVariable long n) {
        Map<String, Object> inc = getIncident(n);
        if (!"recovered".equals(inc.get("status"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "技术故障尚未恢复");
        }
        store.reviewIncident(n);
        return getIncident(n);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> reviewCard(long tid, ReviewReq r, Long previousCardId) {
        Map<String, Object> task = getTask(tid);
        Map<String, Object> report = (Map<String, Object>) task.get("report");
        if (report == null || report.get("order") == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "缺少可审核的业务记录");
        }
        String action = (r == null || r.action == null || r.action.isBlank()) ? "approve" : r.action;
        if (!VALID_ACTIONS.contains(action)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "无效审核动作");
        }
        if ("withdraw".equals(action) && previousCardId == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "缺少原版本");
        }
        String reviewer = (r == null || r.reviewer == null || r.reviewer.isBlank()) ? "本地值班员" : r.reviewer.trim();
        Map<String, String> data = null;
        if (!"withdraw".equals(action)) {
            String reqCause = (r == null || r.cause == null || r.cause.isBlank()) ? null : r.cause.trim();
            String cause = reqCause != null ? reqCause : String.valueOf(report.get("cause"));
            if ("normal".equals(cause) || "unknown".equals(cause) || ("correct".equals(action) && reqCause == null)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请先人工确认根因");
            }
            if (!VALID_CAUSES.contains(cause)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "根因类型仅支持 timeout / skip / slow / pool");
            }
            String reqTitle = (r == null || r.title == null) ? "" : r.title.trim();
            if (CARD_PII.matcher(reqTitle).find()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "卡片不得包含业务编号和个人信息");
            }
            DiagnoseService.Label label = DiagnoseService.LABELS.get(cause);
            data = Map.of(
                    "cause", cause,
                    "title", reqTitle.isEmpty() ? label.title() : reqTitle,
                    "symptom", String.valueOf(report.get("symptom")),
                    "path", String.valueOf(report.get("path")),
                    "exclusions", label.exclusions()
            );
        }
        try {
            Long id = store.reviseCard(tid, String.valueOf(task.get("oid")), data, reviewer, previousCardId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            return out;
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已审核或版本已失效，请刷新知识库");
        }
    }

    @PostMapping("/diagnoses/{tid}/feedback")
    public Map<String, Object> feedback(@PathVariable long tid, @RequestBody(required = false) ReviewReq r) {
        return reviewCard(tid, r, null);
    }

    @PostMapping("/knowledge/{n}/revisions")
    public Map<String, Object> revise(@PathVariable long n, @RequestBody(required = false) ReviewReq r) {
        Long tid = store.findCardTaskId(n);
        if (tid == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "记录不存在");
        }
        return reviewCard(tid, r, n);
    }

    @PostMapping("/knowledge/search")
    public List<Map<String, Object>> search(@RequestBody QueryReq q) {
        if (q == null || q.text == null || q.text.isBlank() || q.text.length() > 256) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "请输入搜索内容");
        }
        if (!embedding.isReady()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "知识索引不可用");
        }
        String cleaned = q.text.replaceAll("HO[0-9]+", "");
        return store.searchCards(cleaned, "");
    }

    @PostMapping("/subscriptions")
    public Map<String, Object> subscribe(@RequestBody SubscriptionReq sub) {
        if (sub == null || sub.recipient == null || !EMAIL_PATTERN.matcher(sub.recipient.trim()).matches()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "请输入有效邮箱地址");
        }
        boolean enabled = sub.enabled == null || sub.enabled;
        store.upsertSubscription(sub.recipient.trim(), enabled);
        return Map.of("recipient", sub.recipient.trim(), "enabled", enabled);
    }

    @GetMapping("/mail")
    public List<Map<String, Object>> mailbox() {
        return store.listMailbox(50);
    }

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        List<Map<String, Object>> recent;
        boolean healthy;
        try {
            recent = store.orders(null, 60);
            healthy = true;
        } catch (Exception ex) {
            recent = List.of();
            healthy = false;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orders", recent);
        out.put("db", healthy);
        out.put("vector", embedding.isReady());
        out.put("vectorEngine", embedding.getEngineMode());
        out.put("model", props.getLlm().isEnabled() ? props.getLlm().effectiveModel() : "");
        out.put("topology", TraceLogService.TOPOLOGY);
        out.put("tasks", store.recentTasks(35));
        out.put("cards", store.listCards(80));
        out.put("subscriptions", store.listSubscriptions());
        out.put("incidents", store.listIncidents(20));
        return out;
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleStatus(ResponseStatusException ex) {
        String reason = ex.getReason() != null ? ex.getReason() : ex.getMessage();
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("detail", reason));
    }
}
