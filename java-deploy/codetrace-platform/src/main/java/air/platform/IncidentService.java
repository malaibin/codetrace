package air.platform;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class IncidentService {
    private final StoreService store;
    private final TraceLogService traceLogs;
    private final Object incidentLock = new Object();

    public IncidentService(StoreService store, TraceLogService traceLogs) {
        this.store = store;
        this.traceLogs = traceLogs;
    }

    @SuppressWarnings("unchecked")
    public void processAlerts(List<Map<String, Object>> alerts) {
        if (alerts == null || alerts.isEmpty()) {
            return;
        }
        synchronized (incidentLock) {
            for (Map<String, Object> a : alerts) {
                Map<String, Object> labels = (Map<String, Object>) a.getOrDefault("labels", Map.of());
                String service = String.valueOf(labels.getOrDefault("service", ""));
                String name = String.valueOf(labels.getOrDefault("alertname", ""));
                String env = String.valueOf(labels.getOrDefault("env", ""));
                if (!"demo".equals(env)) {
                    continue;
                }
                boolean knownRule = ("ticket".equals(service) && "TicketPoolStarved".equals(name))
                        || ("order".equals(service) && "OrderIssueFailures".equals(name));
                if (!knownRule) {
                    continue;
                }
                double start = parseEventTime(a.get("startsAt"));
                String fp = String.valueOf(a.getOrDefault("fingerprint", name));
                String key = fp + "-" + start;
                String status = String.valueOf(a.getOrDefault("status", ""));

                Map<String, Object> known = store.findAlertByKey(key);
                if (known != null) {
                    store.incrementAlertCount(key);
                    if ("resolved".equals(status) && "firing".equals(known.get("status"))) {
                        long incId = ((Number) known.get("incident")).longValue();
                        store.resolveAlert(key);
                        if (!store.hasFiringAlerts(incId)) {
                            store.markIncidentRecovered(incId);
                            store.notifyIncident(incId, "技术恢复", "告警已恢复，存量订单仍需业务复核。");
                        }
                    }
                    continue;
                }
                if (!"firing".equals(status)) {
                    continue;
                }

                double now = store.nowSec();
                List<Map<String, Object>> chains = traceLogs.related(
                        (long) ((start - 30) * 1000.0),
                        (long) (Math.min(now, start + 90) * 1000.0)
                );
                String oid = chains.isEmpty() ? "" : String.valueOf(chains.get(chains.size() - 1).get("order"));
                Set<String> chainOids = new HashSet<>();
                for (Map<String, Object> r : chains) {
                    chainOids.add(String.valueOf(r.get("order")));
                }

                List<Map<String, Object>> candidates = store.activeIncidentCandidates(start);
                Long matchedIncident = null;
                List<?> orderCalls = (List<?>) TraceLogService.TOPOLOGY.get("order").get("calls");
                for (Map<String, Object> c : candidates) {
                    long candId = ((Number) c.get("id")).longValue();
                    String candService = String.valueOf(c.get("service"));
                    String candOid = String.valueOf(c.get("oid"));
                    if (service.equals(candService)
                            || (orderCalls.contains("ticket") && chainOids.contains(candOid)
                            && store.hasNearbyAlert(candId, start))) {
                        matchedIncident = candId;
                        break;
                    }
                }

                long incId = matchedIncident != null ? matchedIncident : store.createIncident(now, oid);
                store.insertAlert(key, incId, name, service, start);
                if (matchedIncident == null) {
                    if (!oid.isBlank()) {
                        store.enqueueTask("监控触发 · " + name, oid, null, incId, "full");
                    } else {
                        store.notifyIncident(incId, "首报", name + " · 缺少共同调用证据，请分别排查。");
                    }
                }
            }
        }
    }

    private static double parseEventTime(Object raw) {
        if (raw instanceof Number n) {
            return n.doubleValue();
        }
        String s = String.valueOf(raw);
        return Instant.parse(s).toEpochMilli() / 1000.0;
    }
}
