package air.platform;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

@ConfigurationProperties(prefix = "ct.platform")
public class PlatformProperties {
    private String dataDir = "./data";
    private String modelDir = "./data/model";
    private String tablePrefix = "ct_";
    private String publicUrl = "";
    private String webhookToken = "local-alertmanager";
    private Map<String, String> labUrls = new HashMap<>();
    private Llm llm = new Llm();

    public PlatformProperties() {
        labUrls.put("order", "http://127.0.0.1:18101");
        labUrls.put("payment", "http://127.0.0.1:18102");
        labUrls.put("ticket", "http://127.0.0.1:18103");
    }

    public static class Llm {
        private String url = "https://api.deepseek.com/chat/completions";
        private String model = "deepseek-chat";
        private String apiKey = "";

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String effectiveUrl() {
            String env = System.getenv("MODEL_URL");
            return (env != null && !env.isBlank()) ? env.trim() : (url == null ? "" : url.trim());
        }

        public String effectiveModel() {
            String env = System.getenv("MODEL_NAME");
            return (env != null && !env.isBlank()) ? env.trim() : (model == null ? "" : model.trim());
        }

        public String effectiveKey() {
            String env = System.getenv("MODEL_KEY");
            if (env != null && !env.isBlank()) {
                return env.trim();
            }
            String ds = System.getenv("DEEPSEEK_API_KEY");
            if (ds != null && !ds.isBlank()) {
                return ds.trim();
            }
            return apiKey == null ? "" : apiKey.trim();
        }

        public boolean isEnabled() {
            return !effectiveUrl().isBlank() && !effectiveModel().isBlank() && !effectiveKey().isBlank();
        }
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public String getModelDir() {
        return modelDir;
    }

    public void setModelDir(String modelDir) {
        this.modelDir = modelDir;
    }

    public String getTablePrefix() {
        return tablePrefix;
    }

    public void setTablePrefix(String tablePrefix) {
        this.tablePrefix = tablePrefix;
    }

    public String getPublicUrl() {
        return publicUrl;
    }

    public void setPublicUrl(String publicUrl) {
        this.publicUrl = publicUrl;
    }

    public String getWebhookToken() {
        return webhookToken;
    }

    public void setWebhookToken(String webhookToken) {
        this.webhookToken = webhookToken;
    }

    public Map<String, String> getLabUrls() {
        return labUrls;
    }

    public void setLabUrls(Map<String, String> labUrls) {
        this.labUrls = labUrls;
    }

    public Llm getLlm() {
        return llm;
    }

    public void setLlm(Llm llm) {
        this.llm = llm;
    }

    public String resolveLabUrl(String service) {
        String base = labUrls.getOrDefault(service, "http://127.0.0.1:18101");
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }
}
