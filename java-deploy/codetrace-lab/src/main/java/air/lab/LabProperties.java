package air.lab;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

@ConfigurationProperties(prefix = "ct.lab")
public class LabProperties {
    private String service = "order";
    private String instance = "";
    private String releasesDir = "./data/releases";
    private String logsDir = "./data/logs";
    private String tablePrefix = "ct_";
    private Map<String, String> urls = new HashMap<>();

    public LabProperties() {
        urls.put("order", "http://127.0.0.1:18101");
        urls.put("payment", "http://127.0.0.1:18102");
        urls.put("ticket", "http://127.0.0.1:18103");
    }

    public String getService() {
        return service;
    }

    public void setService(String service) {
        this.service = service;
    }

    public String getInstance() {
        return instance;
    }

    public void setInstance(String instance) {
        this.instance = instance;
    }

    public String getReleasesDir() {
        return releasesDir;
    }

    public void setReleasesDir(String releasesDir) {
        this.releasesDir = releasesDir;
    }

    public String getLogsDir() {
        return logsDir;
    }

    public void setLogsDir(String logsDir) {
        this.logsDir = logsDir;
    }

    public String getTablePrefix() {
        return tablePrefix;
    }

    public void setTablePrefix(String tablePrefix) {
        this.tablePrefix = tablePrefix;
    }

    public Map<String, String> getUrls() {
        return urls;
    }

    public void setUrls(Map<String, String> urls) {
        this.urls = urls;
    }

    public String tableName() {
        if (!SetUtil.VALID_SERVICES.contains(service)) {
            throw new IllegalArgumentException("Unsupported service: " + service);
        }
        return tablePrefix + service + "_records";
    }

    public String resolveUrl(String target) {
        String base = urls.getOrDefault(target, "http://127.0.0.1:18101");
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    static final class SetUtil {
        static final java.util.Set<String> VALID_SERVICES = java.util.Set.of("order", "payment", "ticket");
    }
}
