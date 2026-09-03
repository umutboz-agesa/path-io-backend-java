package tr.com.agesa.appinsight.worker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tr.com.agesa.appinsight.common.filter.FilterEvaluator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** GCL eşleştirme — payload koşulları, gclData birikimi ve dedup davranışı. */
class GclFunnelMatcherTest {

    private SdkFunnelMatcherTest.FakeStore store;
    private GclFunnelMatcher matcher;

    @BeforeEach
    void setUp() {
        store = new SdkFunnelMatcherTest.FakeStore();
        matcher = new GclFunnelMatcher(new FilterEvaluator(), store, new ObjectMapper());
    }

    private static Map<String, Object> gclStep(int order, Map<String, Object> gcl) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("order", order);
        s.put("source", "gcl");
        s.put("gcl", gcl);
        return s;
    }

    private static Map<String, Object> funnel(String triggerMode, List<Map<String, Object>> steps) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("id", "G1");
        f.put("steps", steps);
        f.put("globalTimeoutMs", 300_000);
        f.put("triggerMode", triggerMode);
        return f;
    }

    private static Map<String, String> event(String severity, String rawPayload, String... kv) {
        Map<String, String> e = new LinkedHashMap<>();
        e.put("device_id", "D1");
        e.put("severity", severity);
        e.put("raw_payload", rawPayload);
        for (int i = 0; i < kv.length; i += 2) {
            e.put(kv[i], kv[i + 1]);
        }
        return e;
    }

    @Test
    @DisplayName("ifade tabanlı koşul jsonPayload ön ekiyle de eşleşiyor")
    void ifadeTabanliKosul() {
        Map<String, String> e = event("ERROR", "{\"data\":{\"statusCode\":500,\"serviceName\":\"bes\"}}");

        // Kök biçim
        assertThat(matcher.stepMatches(Map.of("expression", "data.statusCode = \"500\""), e)).isTrue();
        // jsonPayload ön ekli biçim — GCL'den gelen ifadeler bunu kullanıyor
        assertThat(matcher.stepMatches(Map.of("expression", "jsonPayload.data.serviceName = \"bes\""), e)).isTrue();
        // severity ayrıca bağlama ekleniyor
        assertThat(matcher.stepMatches(Map.of("expression", "severity = \"ERROR\""), e)).isTrue();
        assertThat(matcher.stepMatches(Map.of("expression", "severity = \"INFO\""), e)).isFalse();
    }

    @Test
    @DisplayName("ifade yoksa eski alan kontrolleri uygulanır")
    void eskiAlanKontrolleri() {
        Map<String, String> e = event("INFO", "{}", "category", "BUSINESS", "event", "purchase",
                "screen_name", "CheckoutViewController", "payload_value", "150");

        assertThat(matcher.stepMatches(Map.of("category", "BUSINESS"), e)).isTrue();
        assertThat(matcher.stepMatches(Map.of("category", "NETWORK"), e)).isFalse();
        assertThat(matcher.stepMatches(Map.of("event", "purchase", "screenName", "CheckoutViewController"), e)).isTrue();
        assertThat(matcher.stepMatches(Map.of("payloadValueGt", 100), e)).isTrue();
        assertThat(matcher.stepMatches(Map.of("payloadValueGt", 200), e)).isFalse();
        assertThat(matcher.stepMatches(Map.of("payloadValueLt", 200), e)).isTrue();
    }

    @Test
    @DisplayName("payload_value sayı değilse eşik karşılaştırmaları false döner")
    void sayiOlmayanPayloadValue() {
        Map<String, String> e = event("INFO", "{}", "payload_value", "abc");
        assertThat(matcher.stepMatches(Map.of("payloadValueGt", 1), e)).isFalse();
        assertThat(matcher.stepMatches(Map.of("payloadValueLt", 999), e)).isFalse();
    }

    @Test
    @DisplayName("tek adımlı GCL: cihaz bazlı dedup, screen_visit'te 5sn cooldown")
    void tekAdimliGcl() {
        Map<String, Object> f = funnel("screen_visit",
                new ArrayList<>(List.of(gclStep(1, Map.of("expression", "severity = \"ERROR\"")))));
        Map<String, String> e = event("ERROR", "{\"data\":{\"x\":1}}");

        assertThat(matcher.evaluate(f, "D1", e, 1000).type()).isEqualTo(FunnelDecision.Type.FUNNEL_COMPLETED);
        // Dedup anahtarı CİHAZ bazlı — oturum yok
        assertThat(store.visitKeys).containsExactly("funnel_visit_fired:G1:D1");
        assertThat(matcher.evaluate(f, "D1", e, 2000).type()).isEqualTo(FunnelDecision.Type.SKIPPED_DEDUP);
    }

    @Test
    @DisplayName("çok adımlı GCL: adım payload'ları gclData'da order anahtarıyla birikir")
    void cokAdimliGclDataBirikimi() {
        Map<String, Object> f = funnel("session_once", new ArrayList<>(List.of(
                gclStep(1, Map.of("expression", "data.step = \"bir\"")),
                gclStep(2, Map.of("expression", "data.step = \"iki\"")))));

        assertThat(matcher.evaluate(f, "D1", event("INFO", "{\"data\":{\"step\":\"bir\"}}"), 1000).type())
                .isEqualTo(FunnelDecision.Type.FUNNEL_STARTED);

        FunnelState saved = store.states.values().iterator().next();
        assertThat(saved.gclData()).containsKey("1");

        // Düzeltme öncesi burada TAKILI kalıyordu — GCL yolunda crash-recovery dalı yok
        assertThat(matcher.evaluate(f, "D1", event("INFO", "{\"data\":{\"step\":\"iki\"}}"), 2000).type())
                .isEqualTo(FunnelDecision.Type.FUNNEL_COMPLETED);
        assertThat(store.states).isEmpty();
    }

    @Test
    @DisplayName("SDK ile başlayan funnel'ı GCL matcher başlatmaz")
    void sdkIleBaslayanFunnelBaslatilmaz() {
        Map<String, Object> sdkStep = new LinkedHashMap<>(Map.of("screen", "Home", "matchType", "exact", "source", "sdk"));
        Map<String, Object> f = funnel("session_once", new ArrayList<>(List.of(sdkStep, gclStep(2, Map.of()))));

        assertThat(matcher.evaluate(f, "D1", event("INFO", "{}"), 1000).type())
                .isEqualTo(FunnelDecision.Type.NONE);
        assertThat(store.states).isEmpty();
    }

    @Test
    @DisplayName("bozuk raw_payload: bağlamda yalnız severity kalır, adım payload'ı boş döner")
    void bozukPayload() {
        Map<String, String> e = event("ERROR", "{bozuk json");

        assertThat(matcher.eventContext(e)).containsExactly(Map.entry("severity", "ERROR"));
        assertThat(matcher.flattenEvent(e)).isEmpty();
    }
}
