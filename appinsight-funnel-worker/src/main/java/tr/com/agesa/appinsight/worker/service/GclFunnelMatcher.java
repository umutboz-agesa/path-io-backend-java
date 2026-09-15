package tr.com.agesa.appinsight.worker.service;

import tr.com.agesa.appinsight.common.filter.FilterEvaluator;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code workers/funnelMatcher.ts → evaluateGclFunnel} karşılığı — GCL (Google Cloud Logging)
 * kaynaklı adımların eşleştirilmesi.
 *
 * <h2>SDK matcher'dan üç farkı</h2>
 * <ol>
 *   <li>Eşleşme ekran adına değil, <b>event payload'ına</b> bakar: ya bir filtre ifadesi
 *       ({@code gcl.expression}) ya da eski alan kontrolleri (category/event/screenName…).</li>
 *   <li>Her eşleşen adımın payload'ı {@code gclData}'da <b>adım sırasına göre saklanır</b> —
 *       insight şablonlarında interpolasyon için kullanılıyor.</li>
 *   <li>Tek adımlı funnel'da dedup anahtarı <b>cihaz bazlıdır</b> (oturum yok) ve TTL farklı:
 *       {@code screen_visit} → 5 saniye, aksi hâlde {@code globalTimeout/1000 + 60}.</li>
 * </ol>
 */
@Service
public class GclFunnelMatcher {

    /** Node: screen_visit modunda GCL cooldown'u yalnız 5 saniye. */
    private static final long SCREEN_VISIT_COOLDOWN_SEC = 5;

    private final FilterEvaluator filterEvaluator;
    private final FunnelStateStore stateStore;
    private final ObjectMapper objectMapper;

    public GclFunnelMatcher(FilterEvaluator filterEvaluator,
                            FunnelStateStore stateStore,
                            ObjectMapper objectMapper) {
        this.filterEvaluator = filterEvaluator;
        this.stateStore = stateStore;
        this.objectMapper = objectMapper;
    }

    @SuppressWarnings("unchecked")
    public FunnelDecision evaluate(Map<String, Object> funnel,
                                   String deviceId,
                                   Map<String, String> event,
                                   long ts) {

        String funnelId = String.valueOf(funnel.get("id"));
        List<Map<String, Object>> steps = (List<Map<String, Object>>) funnel.get("steps");
        if (steps == null || steps.isEmpty()) {
            return FunnelDecision.none();
        }
        long globalTimeoutMs = number(funnel.get("globalTimeoutMs"), 1_800_000);
        String triggerMode = funnel.get("triggerMode") == null ? "session_once" : String.valueOf(funnel.get("triggerMode"));
        String screen = event.getOrDefault("screen_name", "");

        String stateKey = stateStore.stateKey(funnelId, deviceId);
        FunnelState state = stateStore.load(stateKey);

        FunnelDecision timeoutDecision = null;
        if (state != null && !state.completed() && ts - state.startedAt() > globalTimeoutMs) {
            timeoutDecision = new FunnelDecision(FunnelDecision.Type.FUNNEL_TIMEOUT, funnelId, deviceId, screen,
                    state.currentStep(), steps.size(), ts, "global_timeout");
            stateStore.delete(stateKey);
            state = null;
        }

        if (state == null) {
            FunnelDecision started = tryStart(funnelId, steps, globalTimeoutMs, triggerMode,
                    deviceId, screen, event, ts, stateKey);
            return timeoutDecision != null ? timeoutDecision : started;
        }

        if (state.completed()) {
            stateStore.delete(stateKey);
            return FunnelDecision.none();
        }

        // SDK matcher'dan farklı: sıradaki adım yoksa ya da GCL değilse SESSİZCE döner —
        // burada crash-recovery tamamlanması YOKTUR.
        if (state.currentStep() >= steps.size()) {
            return FunnelDecision.none();
        }
        Map<String, Object> nextStep = steps.get(state.currentStep());
        if (!"gcl".equals(nextStep.get("source")) || !stepMatches(gclConditions(nextStep), event)) {
            return FunnelDecision.none();
        }

        Map<String, Object> gclData = new LinkedHashMap<>(state.gclData() == null ? Map.of() : state.gclData());
        gclData.put(String.valueOf(nextStep.get("order")), flattenEvent(event));

        FunnelState advanced = new FunnelState(funnelId, deviceId, state.currentStep() + 1,
                state.startedAt(), ts, false, gclData);

        // `>=` — Node'da `>` idi ve SDK yolundaki ile AYNI hatadan dolayı bu dal hiç
        // çalışmıyordu. GCL yolunda sonuç daha ağır: SDK'daki crash-recovery dalının karşılığı
        // burada olmadığı için çok adımlı GCL funnel'ı son adımda TAKILI KALIYOR ve
        // (bir SDK eventi kurtarmazsa) hiç tetiklenmiyordu. Bkz. docs/BACKLOG.md.
        if (advanced.currentStep() >= steps.size()) {
            stateStore.delete(stateKey);
            return new FunnelDecision(FunnelDecision.Type.FUNNEL_COMPLETED, funnelId, deviceId, screen,
                    steps.size(), steps.size(), ts, "funnel_completed", gclData);
        }

        stateStore.save(stateKey, advanced, globalTimeoutMs);
        return new FunnelDecision(FunnelDecision.Type.STEP_ADVANCED, funnelId, deviceId, screen,
                advanced.currentStep(), steps.size(), ts, null);
    }

    private FunnelDecision tryStart(String funnelId,
                                    List<Map<String, Object>> steps,
                                    long globalTimeoutMs,
                                    String triggerMode,
                                    String deviceId,
                                    String screen,
                                    Map<String, String> event,
                                    long ts,
                                    String stateKey) {

        Map<String, Object> firstStep = steps.get(0);
        // GCL matcher yalnız GCL ile BAŞLAYAN funnel'ları başlatır
        if (!"gcl".equals(firstStep.get("source")) || !stepMatches(gclConditions(firstStep), event)) {
            return FunnelDecision.none();
        }

        Map<String, Object> gclData = new LinkedHashMap<>();
        gclData.put(String.valueOf(firstStep.get("order")), flattenEvent(event));

        if (steps.size() > 1) {
            stateStore.save(stateKey,
                    new FunnelState(funnelId, deviceId, 1, ts, ts, false, gclData), globalTimeoutMs);
            return new FunnelDecision(FunnelDecision.Type.FUNNEL_STARTED, funnelId, deviceId, screen,
                    1, steps.size(), ts, null);
        }

        // Tek adımlı GCL: dedup anahtarı CİHAZ bazlı (oturum yok — GCL eventinde session bilgisi yok)
        String visitKey = stateStore.visitKey(funnelId, deviceId, null);
        if (stateStore.exists(visitKey)) {
            return new FunnelDecision(FunnelDecision.Type.SKIPPED_DEDUP, funnelId, deviceId, screen,
                    1, 1, ts, "visit_fired");
        }

        long cooldownSec = "screen_visit".equals(triggerMode)
                ? SCREEN_VISIT_COOLDOWN_SEC
                : (long) Math.ceil(globalTimeoutMs / 1000.0) + 60;
        stateStore.markVisitFired(visitKey, cooldownSec);

        return new FunnelDecision(FunnelDecision.Type.FUNNEL_COMPLETED, funnelId, deviceId, screen,
                1, 1, ts, "single_step_gcl", gclData);
    }

    /**
     * Adım koşulu: {@code expression} varsa filtre motoruna gider, yoksa eski alan
     * kontrolleri uygulanır (geriye dönük uyumluluk).
     */
    boolean stepMatches(Map<String, Object> conditions, Map<String, String> event) {
        String expression = str(conditions.get("expression"));
        if (expression != null && !expression.isEmpty()) {
            return filterEvaluator.evaluate(expression, eventContext(event));
        }

        if (mismatch(conditions.get("category"), event.get("category"))
                || mismatch(conditions.get("event"), event.get("event"))
                || mismatch(conditions.get("screenName"), event.get("screen_name"))
                || mismatch(conditions.get("payloadContent"), event.get("payload_content"))
                || mismatch(conditions.get("transactionOrigin"), event.get("transaction_origin"))
                || mismatch(conditions.get("severity"), event.get("severity"))) {
            return false;
        }

        // Node: Number(event.payload_value) — sayıya çevrilemezse NaN ve her karşılaştırma false
        Double value = parseDouble(event.get("payload_value"));
        Object lt = conditions.get("payloadValueLt");
        if (lt instanceof Number n && !(value != null && value < n.doubleValue())) {
            return false;
        }
        Object gt = conditions.get("payloadValueGt");
        if (gt instanceof Number n && !(value != null && value > n.doubleValue())) {
            return false;
        }
        return true;
    }

    /**
     * Event payload'ını filtre bağlamına çevirir.
     *
     * <p>Node payload'ı İKİ KEZ düzleştiriyor: bir kez köke, bir kez {@code jsonPayload.} ön ekiyle.
     * Böylece hem {@code data.deviceId} hem {@code jsonPayload.data.deviceId} yazılabiliyor —
     * GCL'den gelen ifadeler ikinci biçimi kullanıyor.
     */
    Map<String, String> eventContext(Map<String, String> event) {
        Map<String, String> ctx = new LinkedHashMap<>();
        ctx.put("severity", event.getOrDefault("severity", ""));

        Map<String, Object> payload = parsePayload(event.get("raw_payload"));
        if (payload == null) {
            return ctx;   // Node: parse hatasında yalnız severity döner
        }
        ctx.putAll(filterEvaluator.flattenJson(payload));
        ctx.putAll(filterEvaluator.flattenJson(Map.of("jsonPayload", payload)));
        return ctx;
    }

    /** Adım payload'ı — {@code gclData}'da saklanır, insight şablonunda interpolasyona girer. */
    Map<String, String> flattenEvent(Map<String, String> event) {
        Map<String, Object> payload = parsePayload(event.get("raw_payload"));
        if (payload == null) {
            return Map.of();   // Node: flattenGclEvent parse hatasında BOŞ döner (ctx'ten farklı)
        }
        Map<String, String> flat = new LinkedHashMap<>();
        flat.put("severity", event.getOrDefault("severity", ""));
        flat.putAll(filterEvaluator.flattenJson(payload));
        flat.putAll(filterEvaluator.flattenJson(Map.of("jsonPayload", payload)));
        return flat;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> gclConditions(Map<String, Object> step) {
        Object gcl = step.get("gcl");
        return gcl instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private Map<String, Object> parsePayload(String raw) {
        try {
            return objectMapper.readValue(raw == null ? "{}" : raw, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean mismatch(Object expected, String actual) {
        String want = str(expected);
        return want != null && !want.isEmpty() && !want.equals(actual);
    }

    private static Double parseDouble(String raw) {
        try {
            return raw == null || raw.isEmpty() ? null : Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static long number(Object value, long fallback) {
        return value instanceof Number n ? n.longValue() : fallback;
    }
}
