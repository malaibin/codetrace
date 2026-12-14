package air.platform;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Built-in lightweight Prometheus scraper (5s interval, 24h in-memory retention)
 * and Alertmanager rule evaluator (replaces Prometheus + Alertmanager containers).
 */
@Service
public class MetricsAlertService {
    private static final Logger log = LoggerFactory.getLogger(MetricsAlertService.class);
    private static final long RETENTION_SEC = 24 * 3600L;
    private static final Pattern METRIC_LINE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)(\\{[^}]*})?\\s+([-+0-9.eE]+|NaN)");

    private final PlatformProperties props;
    private final IncidentService incidentService;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    private record Sample(long epochSec, double active, double pending, double callsTotal, double errorsTotal, double errors30s) {}

    private final Deque<Sample> history = new ArrayDeque<>();
    private final Object seriesLock = new Object();

    private static final class RuleState {
        final String alertName;
        final String service;
        final String fingerprint;
        Long pendingSince;
        Long firingStart;

        RuleState(String alertName, String service, String fingerprint) {
            this.alertName = alertName;
            this.service = service;
            this.fingerprint = fingerprint;
        }
    }

    private final RuleState poolRule = new RuleState("TicketPoolStarved", "ticket", "local-pool");
    private final RuleState errorRule = new RuleState("OrderIssueFailures", "order", "local-order-err");

    public MetricsAlertService(PlatformProperties props, IncidentService incidentService) {
        this.props = props;
        this.incidentService = incidentService;
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 3000)
    public void scrapeAndEvaluate() {
        long now = Instant.now().getEpochSecond();
        Map<String, Double> ticketMetrics = scrape("ticket");
        Map<String, Double> orderMetrics = scrape("order");
        if (ticketMetrics.isEmpty() && orderMetrics.isEmpty()) {
            return;
        }

        double active = ticketMetrics.getOrDefault("hikaricp_connections_active", 0.0);
        double pending = ticketMetrics.getOrDefault("hikaricp_connections_pending", 0.0);
        double calls = orderMetrics.getOrDefault("ct_ticket_calls_total", 0.0);
        double errors = orderMetrics.getOrDefault("ct_ticket_errors_total", 0.0);

        double deltaCalls = 0.0;
        double deltaErrors = 0.0;
        synchronized (seriesLock) {
            Sample ref30 = findAtOrBefore(now - 30);
            if (ref30 != null) {
                deltaCalls = Math.max(0.0, calls - ref30.callsTotal);
                deltaErrors = Math.max(0.0, errors - ref30.errorsTotal);
            }
            history.addLast(new Sample(now, active, pending, calls, errors, deltaErrors));
            while (!history.isEmpty() && history.peekFirst().epochSec < now - RETENTION_SEC) {
                history.removeFirst();
            }
        }

        List<Map<String, Object>> events = new ArrayList<>();
        boolean poolCondition = active >= 4.0 && pending > 0.0;
        evaluateRule(poolRule, poolCondition, now, events);

        boolean orderErrCondition = deltaCalls >= 10.0 && (deltaErrors / deltaCalls) > 0.3;
        evaluateRule(errorRule, orderErrCondition, now, events);

        if (!events.isEmpty()) {
            try {
                incidentService.processAlerts(events);
            } catch (Exception ex) {
                log.warn("Failed processing internal alerts: {}", ex.getMessage());
            }
        }
    }

    private void evaluateRule(RuleState rule, boolean activeNow, long nowSec, List<Map<String, Object>> out) {
        if (activeNow) {
            if (rule.pendingSince == null) {
                rule.pendingSince = nowSec;
            }
            // Mirror `for: 10s` in rules.yml
            if (nowSec - rule.pendingSince >= 10) {
                if (rule.firingStart == null) {
                    rule.firingStart = nowSec;
                }
                out.add(buildAlertPayload(rule, "firing", rule.firingStart));
            }
        } else {
            rule.pendingSince = null;
            if (rule.firingStart != null) {
                out.add(buildAlertPayload(rule, "resolved", rule.firingStart));
                rule.firingStart = null;
            }
        }
    }

    private static Map<String, Object> buildAlertPayload(RuleState rule, String status, long startSec) {
        Map<String, Object> alert = new LinkedHashMap<>();
        alert.put("status", status);
        alert.put("fingerprint", rule.fingerprint);
        alert.put("startsAt", Instant.ofEpochSecond(startSec).toString());
        alert.put("labels", Map.of(
                "alertname", rule.alertName,
                "service", rule.service,
                "severity", "critical",
                "env", "demo"
        ));
        return alert;
    }

    private Sample findAtOrBefore(long targetSec) {
        Sample best = null;
        for (Sample s : history) {
            if (s.epochSec <= targetSec) {
                best = s;
            } else {
                break;
            }
        }
        return best != null ? best : history.peekFirst();
    }

    private Map<String, Double> scrape(String service) {
        String url = props.resolveLabUrl(service) + "/actuator/prometheus";
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                return Map.of();
            }
            Map<String, Double> out = new LinkedHashMap<>();
            for (String line : resp.body().split("\n")) {
                if (line.isBlank() || line.startsWith("#")) continue;
                Matcher m = METRIC_LINE.matcher(line.trim());
                if (m.find()) {
                    String name = m.group(1);
                    String valStr = m.group(3);
                    if (!"NaN".equals(valStr)) {
                        try {
                            out.put(name, Double.parseDouble(valStr));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
            return out;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    public Map<String, List<List<Number>>> queryMetrics(double tsSec) {
        long start = (long) Math.floor(tsSec - 60);
        long end = (long) Math.ceil(Math.min(tsSec + 60, Instant.now().getEpochSecond()));
        List<List<Number>> active = new ArrayList<>();
        List<List<Number>> pending = new ArrayList<>();
        List<List<Number>> errors = new ArrayList<>();
        synchronized (seriesLock) {
            for (Sample s : history) {
                if (s.epochSec >= start && s.epochSec <= end) {
                    active.add(List.of(s.epochSec, round2(s.active)));
                    pending.add(List.of(s.epochSec, round2(s.pending)));
                    errors.add(List.of(s.epochSec, round2(s.errors30s)));
                }
            }
        }
        Map<String, List<List<Number>>> out = new LinkedHashMap<>();
        out.put("active", active);
        out.put("pending", pending);
        out.put("errors", errors);
        return out;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
