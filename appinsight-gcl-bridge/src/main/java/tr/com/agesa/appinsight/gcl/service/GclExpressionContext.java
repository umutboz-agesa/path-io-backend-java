package tr.com.agesa.appinsight.gcl.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import tr.com.agesa.appinsight.common.filter.FilterEvaluator;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GCL olayından filtre ifadesi bağlamı üretir ({@code gclBridge.ts → gclEventCtx}).
 *
 * <p>Payload <b>iki kez</b> düzleştirilir: bir kez köke ({@code data.payload.content}), bir kez
 * {@code jsonPayload.} ön ekiyle ({@code jsonPayload.data.payload.content}). Sebebi GCL Log
 * Explorer'ın tam yol biçimini kullanması — kullanıcı ifadeyi oradan kopyalayıp yapıştırdığında
 * da çalışsın diye. {@code severity} zarf düzeyinde olduğu için ayrıca ekleniyor.
 */
@Component
public class GclExpressionContext {

    private final FilterEvaluator filterEvaluator;
    private final ObjectMapper objectMapper;

    public GclExpressionContext(FilterEvaluator filterEvaluator, ObjectMapper objectMapper) {
        this.filterEvaluator = filterEvaluator;
        this.objectMapper = objectMapper;
    }

    public Map<String, String> build(Map<String, String> event) {
        Map<String, String> ctx = new LinkedHashMap<>();
        ctx.put("severity", event.getOrDefault("severity", ""));

        Map<String, Object> payload = parse(event.get("raw_payload"));
        if (payload == null) {
            return ctx;
        }
        ctx.putAll(filterEvaluator.flattenJson(payload));
        ctx.putAll(filterEvaluator.flattenJson(Map.of("jsonPayload", payload)));
        return ctx;
    }

    /** İfade değerlendirilemezse {@code true} döner — {@link FilterEvaluator} davranışı. */
    public boolean matches(String expression, Map<String, String> ctx) {
        return filterEvaluator.evaluate(expression, ctx);
    }

    private Map<String, Object> parse(String raw) {
        try {
            return raw == null ? null : objectMapper.readValue(raw, new TypeReference<>() {
            });
        } catch (Exception e) {
            return null;
        }
    }
}
