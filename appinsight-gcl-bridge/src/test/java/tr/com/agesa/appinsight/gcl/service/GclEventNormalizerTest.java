package tr.com.agesa.appinsight.gcl.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tr.com.agesa.appinsight.common.filter.FilterEvaluator;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GCL zarfının normalize edilmesi ve ifade bağlamı.
 *
 * <p>Örnek zarf yapısı gerçek GCL loglarından alındı: {@code severity} ve {@code timestamp}
 * zarf düzeyinde, uygulama verisi {@code jsonPayload} altında, cihaz kimliği
 * {@code jsonPayload.data.deviceId}.
 */
class GclEventNormalizerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final GclEventNormalizer normalizer = new GclEventNormalizer(objectMapper);
    private final GclExpressionContext context =
            new GclExpressionContext(new FilterEvaluator(), objectMapper);

    private Map<String, Object> envelope(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("zarf normalize edilir; timestamp epoch ms'e çevrilir")
    void zarfNormalizeEdilir() {
        Map<String, Object> raw = envelope("""
                {"severity":"ERROR","timestamp":"2026-04-25T20:29:42.499Z",
                 "jsonPayload":{"type":"NETWORK","data":{"deviceId":"D-1","statusCode":500}}}
                """);

        Map<String, String> event = normalizer.normalize(raw, "APP-1");

        assertThat(event).containsEntry("type", "gcl_event")
                .containsEntry("device_id", "D-1")
                .containsEntry("app_id", "APP-1")
                .containsEntry("severity", "ERROR")
                // Node ile doğrulandı: new Date("2026-04-25T20:29:42.499Z").getTime() === 1777148982499
                .containsEntry("ts", "1777148982499");
        // Payload'ın tamamı string olarak taşınır — alan alan eşleme YOK
        assertThat(event.get("raw_payload")).contains("\"statusCode\":500");
    }

    @Test
    @DisplayName("deviceId yoksa olay elenir (null döner)")
    void deviceIdYoksaElenir() {
        assertThat(normalizer.normalize(
                envelope("{\"jsonPayload\":{\"data\":{}}}"), "APP-1")).isNull();
        assertThat(normalizer.normalize(
                envelope("{\"jsonPayload\":{\"data\":{\"deviceId\":\"\"}}}"), "APP-1")).isNull();
    }

    @Test
    @DisplayName("jsonPayload yoksa olay elenir")
    void jsonPayloadYoksaElenir() {
        assertThat(normalizer.normalize(envelope("{\"severity\":\"INFO\"}"), "APP-1")).isNull();
    }

    @Test
    @DisplayName("timestamp yoksa ya da bozuksa şimdiki zaman kullanılır")
    void bozukTimestampSimdiOlur() {
        long before = System.currentTimeMillis();
        Map<String, String> event = normalizer.normalize(
                envelope("{\"timestamp\":\"bozuk\",\"jsonPayload\":{\"data\":{\"deviceId\":\"D-1\"}}}"), "APP-1");
        long ts = Long.parseLong(event.get("ts"));

        assertThat(ts).isBetween(before, System.currentTimeMillis() + 1000);
    }

    @Test
    @DisplayName("ifade bağlamı hem kısa hem jsonPayload ön ekli yolu içerir")
    void ifadeBaglamiIkiYoluDaIcerir() {
        Map<String, String> event = normalizer.normalize(envelope("""
                {"severity":"ERROR","timestamp":"2026-04-25T20:29:42.499Z",
                 "jsonPayload":{"data":{"deviceId":"D-1","serviceName":"bes","statusCode":500}}}
                """), "APP-1");

        Map<String, String> ctx = context.build(event);

        // Kısa yol — kullanıcı elle yazarsa
        assertThat(ctx).containsEntry("data.serviceName", "bes")
                .containsEntry("data.statusCode", "500")
                // GCL Log Explorer'dan kopyalanan tam yol
                .containsEntry("jsonPayload.data.serviceName", "bes")
                // severity zarf düzeyinde, ayrıca eklenir
                .containsEntry("severity", "ERROR");

        assertThat(context.matches("jsonPayload.data.statusCode = \"500\"", ctx)).isTrue();
        assertThat(context.matches("data.serviceName = \"hayat\"", ctx)).isFalse();
    }

    @Test
    @DisplayName("bozuk raw_payload'da bağlamda yalnız severity kalır")
    void bozukPayloadBaglami() {
        Map<String, String> event = Map.of("severity", "WARNING", "raw_payload", "{bozuk");
        assertThat(context.build(event)).containsExactly(Map.entry("severity", "WARNING"));
    }
}
