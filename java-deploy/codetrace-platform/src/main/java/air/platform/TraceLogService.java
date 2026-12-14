package air.platform;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class TraceLogService {
    public static final Map<String, Map<String, Object>> TOPOLOGY;
    static {
        Map<String, Map<String, Object>> topo = new LinkedHashMap<>();
        topo.put("order", Map.of("owner", "订单研发", "calls", List.of("payment", "ticket"), "resources", List.of("ct_order_records")));
        topo.put("payment", Map.of("owner", "支付研发", "calls", List.of("order"), "resources", List.of("ct_payment_records")));
        topo.put("ticket", Map.of("owner", "出票研发", "calls", List.of(), "resources", List.of("ct_ticket_records", "supplier")));
        TOPOLOGY = topo;
    }

    private final PlatformProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public TraceLogService(PlatformProperties props) {
        this.props = props;
    }

    public Path logsDir() {
        return Path.of(props.getDataDir(), "logs");
    }

    public Path evidenceDir() {
        return Path.of(props.getDataDir(), "evidence");
    }

    public List<Map<String, Object>> logs(String service, long startMs, long endMs, String trace) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String suffix : List.of(".1", "")) {
            Path path = logsDir().resolve(service + ".jsonl" + suffix);
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    try {
                        Map<String, Object> r = mapper.readValue(line, MAP_TYPE);
                        long ts = ((Number) r.getOrDefault("ts", 0L)).longValue();
                        if (ts >= startMs && ts <= endMs && (trace == null || trace.equals(r.get("trace")))) {
                            out.add(r);
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return out;
    }

    public List<Map<String, Object>> traceOf(Map<String, Object> row) {
        long ts = ((Number) row.get("ts")).longValue();
        String trace = String.valueOf(row.get("trace"));
        String oid = String.valueOf(row.get("oid"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (String svc : TOPOLOGY.keySet()) {
            for (Map<String, Object> r : logs(svc, ts - 5000L, ts + 30000L, trace)) {
                if (oid.equals(r.get("order"))) {
                    out.add(r);
                }
            }
        }
        out.sort(Comparator.comparingLong(r -> ((Number) r.get("ts")).longValue()));
        return out;
    }

    public List<Map<String, Object>> related(long startMs, long endMs) {
        Map<String, Map<String, Object>> ticket = new HashMap<>();
        for (Map<String, Object> r : logs("ticket", startMs, endMs, null)) {
            if ("CONNECTION_TIMEOUT".equals(r.get("event"))) {
                ticket.put(String.valueOf(r.get("trace")), r);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : logs("order", startMs, endMs, null)) {
            if ("DOWNSTREAM_ERROR".equals(r.get("event"))) {
                Map<String, Object> t = ticket.get(String.valueOf(r.get("trace")));
                if (t != null && String.valueOf(t.get("parent")).equals(String.valueOf(r.get("span")))) {
                    out.add(r);
                }
            }
        }
        return out;
    }
}
