package tr.com.agesa.appinsight.gcl.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GCL log zarfını Redis stream'e yazılacak düz olaya çevirir
 * ({@code workers/gclBridge.ts → normalize}).
 *
 * <h2>Neden alanlar tek tek eşlenmiyor</h2>
 * Yalnız yönlendirme için gereken alanlar ayrıştırılıyor ({@code device_id}, {@code ts},
 * {@code severity}); {@code jsonPayload}'ın tamamı <b>JSON string olarak</b>
 * {@code raw_payload} alanında taşınıyor. Filtre ifadeleri bu string'i çalışma anında
 * düzleştiriyor, böylece yeni bir alan sorgulanmak istendiğinde kod değişikliği gerekmiyor.
 *
 * <p>{@code jsonPayload} yoksa ya da {@code data.deviceId} boşsa olay <b>elenir</b> (null döner)
 * — cihaza bağlanamayan log funnel'a giremez.
 */
@Component
public class GclEventNormalizer {

    private final ObjectMapper objectMapper;

    public GclEventNormalizer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Redis stream alanları — sıra Node'daki nesne sırasıyla aynı. */
    @SuppressWarnings("unchecked")
    public Map<String, String> normalize(Map<String, Object> raw, String appId) {
        Object payloadObj = raw.get("jsonPayload");
        if (!(payloadObj instanceof Map<?, ?>)) {
            return null;
        }
        Map<String, Object> payload = (Map<String, Object>) payloadObj;

        Object dataObj = payload.get("data");
        Map<?, ?> data = dataObj instanceof Map<?, ?> m ? m : Map.of();
        Object deviceId = data.get("deviceId");
        if (deviceId == null || String.valueOf(deviceId).isEmpty()) {
            return null;
        }

        Map<String, String> event = new LinkedHashMap<>();
        event.put("type", "gcl_event");
        event.put("device_id", String.valueOf(deviceId));
        event.put("app_id", appId);
        event.put("ts", String.valueOf(epochMillis(raw.get("timestamp"))));
        event.put("severity", raw.get("severity") == null ? "" : String.valueOf(raw.get("severity")));
        // Hedef filtresi bu üç alanı event'ten okuyor (StepMatcher.targetFilterMatches).
        // Node bunları yazmıyordu; alanlar boş kaldığı için GCL funnel'ında platform ya da
        // sürüm ölçütü koymak HER olayı sessizce eliyordu. Ham log zaten taşıyor, aktarıyoruz.
        Map<?, ?> source = payload.get("source") instanceof Map<?, ?> m ? m : Map.of();
        event.put("platform", str(source.get("platform")));
        event.put("os_version", str(source.get("os_version")));
        event.put("app_version", str(payload.get("version")));
        event.put("raw_payload", toJson(payload));
        return event;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** Node: {@code new Date(raw.timestamp).getTime()}; timestamp yoksa/çözülemezse şimdi. */
    private static long epochMillis(Object timestamp) {
        if (timestamp == null) {
            return System.currentTimeMillis();
        }
        try {
            return Instant.parse(String.valueOf(timestamp)).toEpochMilli();
        } catch (DateTimeParseException e) {
            return System.currentTimeMillis();
        }
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return "{}";
        }
    }
}
