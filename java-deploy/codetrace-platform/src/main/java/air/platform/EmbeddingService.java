package air.platform;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java BERT WordPiece tokenizer + ONNX Runtime (1.16.3, glibc 2.17 compatible)
 * with graceful fallback to deterministic 512-dim character n-gram hashing if native runtime is unavailable.
 */
@Service
public class EmbeddingService {
    private static final Logger log = LoggerFactory.getLogger(EmbeddingService.class);
    private static final int DIM = 512;
    private static final int MAX_LEN = 256;
    private static final String QUERY_PREFIX = "为这个句子生成表示以用于检索相关文章：";

    private final PlatformProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Object inferLock = new Object();
    private final Map<String, float[]> cache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > 256;
                }
            }
    );

    private BertWordPieceTokenizer tokenizer;
    private OrtEnvironment env;
    private OrtSession session;
    private volatile boolean onnxReady = false;
    private volatile String engineMode = "lexical-fallback";

    public EmbeddingService(PlatformProperties props) {
        this.props = props;
    }

    @PostConstruct
    public void init() {
        Path modelDir = Path.of(props.getModelDir());
        Path tokPath = modelDir.resolve("tokenizer.json");
        Path onnxPath = modelDir.resolve("model_quantized.onnx");
        if (!Files.isRegularFile(tokPath) || !Files.isRegularFile(onnxPath)) {
            log.warn("ONNX model files not found in {}, using pure-Java lexical vector fallback", modelDir.toAbsolutePath());
            return;
        }
        try {
            this.tokenizer = BertWordPieceTokenizer.load(tokPath, mapper);
            this.env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            opts.setIntraOpNumThreads(1);
            opts.setInterOpNumThreads(1);
            opts.addConfigEntry("session.intra_op.allow_spinning", "0");
            this.session = env.createSession(onnxPath.toAbsolutePath().toString(), opts);
            // Smoke test once at startup
            float[] probe = encodeOnnx("支付成功订单结果未知");
            if (probe.length == DIM) {
                this.onnxReady = true;
                this.engineMode = "bge-small-zh-v1.5 (ONNX)";
                log.info("Loaded local Chinese embedding model from {}", modelDir.toAbsolutePath());
            }
        } catch (Throwable ex) {
            log.warn("ONNX Runtime initialization failed ({}), falling back to pure-Java lexical vectors", ex.getMessage());
            closeQuietly();
            this.onnxReady = false;
            this.engineMode = "lexical-fallback";
        }
    }

    @PreDestroy
    public void closeQuietly() {
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        try {
            if (env != null) env.close();
        } catch (Exception ignored) {
        }
    }

    public boolean isReady() {
        return true;
    }

    public boolean isOnnxReady() {
        return onnxReady;
    }

    public String getEngineMode() {
        return engineMode;
    }

    public float[] encode(String text, boolean query) {
        String safe = text == null ? "" : text.trim();
        String key = (query ? "Q:" : "D:") + safe;
        float[] cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        float[] vec;
        if (onnxReady) {
            try {
                vec = encodeOnnx((query ? QUERY_PREFIX : "") + safe);
            } catch (Throwable ex) {
                log.warn("ONNX encode error, using fallback: {}", ex.getMessage());
                vec = encodeFallback(safe);
            }
        } else {
            vec = encodeFallback(safe);
        }
        cache.put(key, vec);
        return vec;
    }

    private float[] encodeOnnx(String input) throws Exception {
        int[] ids = tokenizer.encode(input, MAX_LEN);
        long[] inputIds = new long[ids.length];
        long[] tokenTypeIds = new long[ids.length];
        long[] attentionMask = new long[ids.length];
        for (int i = 0; i < ids.length; i++) {
            inputIds[i] = ids[i];
            tokenTypeIds[i] = 0L;
            attentionMask[i] = 1L;
        }
        long[] shape = new long[]{1, ids.length};
        synchronized (inferLock) {
            try (OnnxTensor tIds = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), shape);
                 OnnxTensor tTypes = OnnxTensor.createTensor(env, LongBuffer.wrap(tokenTypeIds), shape);
                 OnnxTensor tMask = OnnxTensor.createTensor(env, LongBuffer.wrap(attentionMask), shape)) {
                Map<String, OnnxTensor> feeds = new HashMap<>();
                feeds.put("input_ids", tIds);
                feeds.put("token_type_ids", tTypes);
                feeds.put("attention_mask", tMask);
                try (OrtSession.Result result = session.run(feeds)) {
                    float[][][] output = (float[][][]) result.get(0).getValue();
                    float[] cls = output[0][0];
                    return normalize(cls);
                }
            }
        }
    }

    private float[] encodeFallback(String text) {
        float[] vec = new float[DIM];
        String norm = text.toLowerCase().replaceAll("\\s+", "");
        for (int i = 0; i < norm.length(); i++) {
            addFeature(vec, norm.substring(i, i + 1), 1.0f);
            if (i + 1 < norm.length()) {
                addFeature(vec, norm.substring(i, i + 2), 1.6f);
            }
            if (i + 2 < norm.length()) {
                addFeature(vec, norm.substring(i, i + 3), 1.2f);
            }
        }
        return normalize(vec);
    }

    private static void addFeature(float[] vec, String gram, float weight) {
        int h = gram.hashCode();
        int idx = Math.floorMod(h, DIM);
        float sign = ((h >>> 16) & 1) == 0 ? 1.0f : -1.0f;
        vec[idx] += sign * weight;
    }

    private static float[] normalize(float[] raw) {
        if (raw.length != DIM) {
            throw new IllegalStateException("Expected embedding dim " + DIM + ", got " + raw.length);
        }
        double sum = 0.0;
        for (float v : raw) {
            sum += (double) v * (double) v;
        }
        double norm = Math.sqrt(sum);
        float[] out = new float[DIM];
        if (norm > 0 && Double.isFinite(norm)) {
            for (int i = 0; i < DIM; i++) {
                out[i] = (float) (raw[i] / norm);
            }
        }
        return out;
    }

    public static byte[] toBytes(float[] vec) {
        ByteBuffer buf = ByteBuffer.allocate(vec.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vec) {
            buf.putFloat(v);
        }
        return buf.array();
    }

    public static float[] fromBytes(byte[] bytes) {
        if (bytes == null || bytes.length != DIM * 4) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[DIM];
        for (int i = 0; i < DIM; i++) {
            out[i] = buf.getFloat();
        }
        return out;
    }

    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * (double) b[i];
        }
        return Math.max(-1.0, Math.min(1.0, dot));
    }

    static final class BertWordPieceTokenizer {
        private final Map<String, Integer> vocab;
        private final int clsId;
        private final int sepId;
        private final int unkId;
        private final String prefix;
        private final int maxCharsPerWord;

        private BertWordPieceTokenizer(Map<String, Integer> vocab, int clsId, int sepId, int unkId, String prefix, int maxCharsPerWord) {
            this.vocab = vocab;
            this.clsId = clsId;
            this.sepId = sepId;
            this.unkId = unkId;
            this.prefix = prefix;
            this.maxCharsPerWord = maxCharsPerWord;
        }

        static BertWordPieceTokenizer load(Path path, ObjectMapper mapper) throws Exception {
            JsonNode root = mapper.readTree(Files.newBufferedReader(path));
            JsonNode model = root.path("model");
            Map<String, Integer> vocab = new HashMap<>(32768);
            var fields = model.path("vocab").fields();
            while (fields.hasNext()) {
                var e = fields.next();
                vocab.put(e.getKey(), e.getValue().asInt());
            }
            int cls = vocab.getOrDefault("[CLS]", 101);
            int sep = vocab.getOrDefault("[SEP]", 102);
            int unk = vocab.getOrDefault(model.path("unk_token").asText("[UNK]"), 100);
            String prefix = model.path("continuing_subword_prefix").asText("##");
            int maxChars = model.path("max_input_chars_per_word").asInt(100);
            return new BertWordPieceTokenizer(vocab, cls, sep, unk, prefix, maxChars);
        }

        int[] encode(String text, int maxLen) {
            List<Integer> ids = new ArrayList<>(64);
            ids.add(clsId);
            String normalized = normalize(text);
            for (String token : preTokenize(normalized)) {
                if (ids.size() >= maxLen - 1) {
                    break;
                }
                wordPiece(token, ids, maxLen - 1);
            }
            ids.add(sepId);
            int[] out = new int[ids.size()];
            for (int i = 0; i < ids.size(); i++) {
                out[i] = ids.get(i);
            }
            return out;
        }

        private String normalize(String text) {
            StringBuilder sb = new StringBuilder(text.length() * 2);
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                if (cp == 0 || cp == 0xFFFD || isControl(cp)) {
                    continue;
                }
                if (isWhitespace(cp)) {
                    sb.append(' ');
                } else if (isChineseChar(cp)) {
                    sb.append(' ').appendCodePoint(cp).append(' ');
                } else {
                    sb.appendCodePoint(cp);
                }
            }
            return sb.toString();
        }

        private List<String> preTokenize(String text) {
            List<String> out = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                if (isWhitespace(cp)) {
                    if (cur.length() > 0) {
                        out.add(cur.toString());
                        cur.setLength(0);
                    }
                } else if (isPunctuation(cp)) {
                    if (cur.length() > 0) {
                        out.add(cur.toString());
                        cur.setLength(0);
                    }
                    out.add(new String(Character.toChars(cp)));
                } else {
                    cur.appendCodePoint(cp);
                }
            }
            if (cur.length() > 0) {
                out.add(cur.toString());
            }
            return out;
        }

        private void wordPiece(String word, List<Integer> out, int limit) {
            if (word.length() > maxCharsPerWord) {
                if (out.size() < limit) out.add(unkId);
                return;
            }
            Integer whole = vocab.get(word);
            if (whole != null) {
                if (out.size() < limit) out.add(whole);
                return;
            }
            // Fallback to lowercase if uppercase ASCII word isn't directly in vocab
            String target = word;
            List<Integer> subIds = new ArrayList<>();
            int start = 0;
            boolean bad = false;
            while (start < target.length()) {
                int end = target.length();
                Integer found = null;
                while (start < end) {
                    String sub = target.substring(start, end);
                    if (start > 0) {
                        sub = prefix + sub;
                    }
                    Integer id = vocab.get(sub);
                    if (id == null) {
                        id = vocab.get(sub.toLowerCase());
                    }
                    if (id != null) {
                        found = id;
                        break;
                    }
                    end--;
                }
                if (found == null) {
                    bad = true;
                    break;
                }
                subIds.add(found);
                start = end;
            }
            if (bad) {
                if (out.size() < limit) out.add(unkId);
            } else {
                for (int id : subIds) {
                    if (out.size() >= limit) break;
                    out.add(id);
                }
            }
        }

        private static boolean isWhitespace(int cp) {
            return cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r'
                    || Character.getType(cp) == Character.SPACE_SEPARATOR;
        }

        private static boolean isControl(int cp) {
            if (cp == '\t' || cp == '\n' || cp == '\r') return false;
            int t = Character.getType(cp);
            return t == Character.CONTROL || t == Character.FORMAT;
        }

        private static boolean isPunctuation(int cp) {
            if ((cp >= 33 && cp <= 47) || (cp >= 58 && cp <= 64)
                    || (cp >= 91 && cp <= 96) || (cp >= 123 && cp <= 126)) {
                return true;
            }
            int t = Character.getType(cp);
            return t == Character.CONNECTOR_PUNCTUATION || t == Character.DASH_PUNCTUATION
                    || t == Character.START_PUNCTUATION || t == Character.END_PUNCTUATION
                    || t == Character.INITIAL_QUOTE_PUNCTUATION || t == Character.FINAL_QUOTE_PUNCTUATION
                    || t == Character.OTHER_PUNCTUATION;
        }

        private static boolean isChineseChar(int cp) {
            return (cp >= 0x4E00 && cp <= 0x9FFF)
                    || (cp >= 0x3400 && cp <= 0x4DBF)
                    || (cp >= 0x20000 && cp <= 0x2A6DF)
                    || (cp >= 0x2A700 && cp <= 0x2B73F)
                    || (cp >= 0x2B740 && cp <= 0x2B81F)
                    || (cp >= 0x2B820 && cp <= 0x2CEAF)
                    || (cp >= 0xF900 && cp <= 0xFAFF)
                    || (cp >= 0x2F800 && cp <= 0x2FA1F);
        }
    }
}
