package tr.com.agesa.appinsight.worker.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient;
import tr.com.agesa.appinsight.realtime.client.TriggerContextDto;
import tr.com.agesa.appinsight.worker.config.WorkerProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code workers/funnelMatcher.ts → matchSdkEvent} karşılığı — bir ekran eventini tüm aktif
 * funnel'lara karşı değerlendirir.
 *
 * <p>Akış Node ile aynı sırada:
 * <ol>
 *   <li>Ham ekran adı <b>kanonik ada</b> çevrilir</li>
 *   <li>{@code appeared} eventlerinde tek adımlı {@code screen_visit} funnel'ların dedup
 *       anahtarı temizlenir (aşağıya bak)</li>
 *   <li>Hedef filtresinden geçen funnel'lar tek tek durum makinesine verilir</li>
 * </ol>
 */
@Service
public class FunnelMatchingService {

    private static final Logger log = LoggerFactory.getLogger(FunnelMatchingService.class);
    /** Kararların ayrı bir logger'a yazılması, gölge diff'te satırları ayıklamayı kolaylaştırıyor. */
    private static final Logger decisionLog = LoggerFactory.getLogger("funnel.decision");

    private final ActiveFunnelCache funnelCache;
    private final CanonicalScreenResolver canonicalResolver;
    private final StepMatcher stepMatcher;
    private final SdkFunnelMatcher sdkMatcher;
    private final GclFunnelMatcher gclMatcher;
    private final FunnelStateStore stateStore;
    private final RealtimeDispatchClient dispatchClient;
    private final WorkerProperties properties;

    public FunnelMatchingService(ActiveFunnelCache funnelCache,
                                 CanonicalScreenResolver canonicalResolver,
                                 StepMatcher stepMatcher,
                                 SdkFunnelMatcher sdkMatcher,
                                 GclFunnelMatcher gclMatcher,
                                 FunnelStateStore stateStore,
                                 RealtimeDispatchClient dispatchClient,
                                 WorkerProperties properties) {
        this.funnelCache = funnelCache;
        this.canonicalResolver = canonicalResolver;
        this.stepMatcher = stepMatcher;
        this.sdkMatcher = sdkMatcher;
        this.gclMatcher = gclMatcher;
        this.stateStore = stateStore;
        this.dispatchClient = dispatchClient;
        this.properties = properties;
    }

    @SuppressWarnings("unchecked")
    public List<FunnelDecision> matchScreenEvent(UUID appId, Map<String, String> event) {
        String deviceId = event.get("device_id");
        String rawScreen = firstNonNull(event.get("screen_name"), event.get("screen"));
        if (deviceId == null || rawScreen == null) {
            return List.of();
        }

        String eventType = firstNonNull(event.get("event_type"), event.get("event"));
        String sessionId = event.getOrDefault("session_id", "");
        String platform = event.getOrDefault("platform", "");
        long ts = parseLong(event.get("ts"), System.currentTimeMillis());
        long durationMs = parseLong(firstNonNull(event.get("duration_ms"), event.get("duration")), 0);

        String screen = canonicalResolver.resolve(appId, rawScreen, platform);
        List<Map<String, Object>> funnels = funnelCache.activeFunnels(appId);

        if ("appeared".equals(eventType)) {
            clearVisitFiredOnAppear(funnels, deviceId, screen);
        }

        List<FunnelDecision> decisions = new ArrayList<>();
        for (Map<String, Object> funnel : funnels) {
            Map<String, Object> targetFilter = (Map<String, Object>) funnel.get("targetFilter");
            if (!stepMatcher.targetFilterMatches(targetFilter, event)) {
                continue;
            }
            FunnelDecision decision = sdkMatcher.evaluate(funnel, deviceId, sessionId, screen, eventType, ts, durationMs);
            if (decision.type() != FunnelDecision.Type.NONE) {
                decisions.add(decision);
                decisionLog.info("{}", decision.toDiffLine());
                dispatch(appId, decision, event, "sdk");
            }
        }
        return decisions;
    }

    /**
     * GCL (bulut log) eventi için funnel eşleştirmesi — Node {@code matchGclEvent} karşılığı.
     *
     * <p>SDK yolundan üç farkı var ve üçü de Node'dan birebir alınmıştır:
     * <ol>
     *   <li>Yalnız <b>{@code source: "gcl"} adımı içeren</b> funnel'lar değerlendirilir;
     *       hiç yoksa mesaj boşuna işlenmez.</li>
     *   <li>Kanonik ekran çözümlemesi YOK — GCL eventindeki {@code screen_name} olduğu gibi
     *       kullanılır (bulut log'u SDK ekran envanterine bağlı değil).</li>
     *   <li>{@code appeared} özel durumu YOK — GCL eventinde ekran ziyareti semantiği yok.</li>
     * </ol>
     */
    @SuppressWarnings("unchecked")
    public List<FunnelDecision> matchGclEvent(UUID appId, Map<String, String> event) {
        String deviceId = event.get("device_id");
        if (deviceId == null || deviceId.isBlank()) {
            return List.of();
        }
        long ts = parseLong(event.get("ts"), System.currentTimeMillis());

        List<FunnelDecision> decisions = new ArrayList<>();
        for (Map<String, Object> funnel : funnelCache.activeFunnels(appId)) {
            if (!hasGclStep(funnel)) {
                continue;
            }
            Map<String, Object> targetFilter = (Map<String, Object>) funnel.get("targetFilter");
            if (!stepMatcher.targetFilterMatches(targetFilter, event)) {
                continue;
            }
            FunnelDecision decision = gclMatcher.evaluate(funnel, deviceId, event, ts);
            if (decision.type() != FunnelDecision.Type.NONE) {
                decisions.add(decision);
                decisionLog.info("{}", decision.toDiffLine());
                dispatch(appId, decision, event, "gcl");
            }
        }
        return decisions;
    }

    @SuppressWarnings("unchecked")
    private static boolean hasGclStep(Map<String, Object> funnel) {
        List<Map<String, Object>> steps = (List<Map<String, Object>>) funnel.get("steps");
        if (steps == null) {
            return false;
        }
        return steps.stream().anyMatch(step -> "gcl".equals(step.get("source")));
    }

    /**
     * Tamamlanma ve timeout kararlarını realtime servisine iletir.
     *
     * <p><b>Gölge modda dispatch YAPILMAZ.</b> Node aynı eventi işleyip kendi push'unu
     * gönderiyor; Java da gönderirse cihaz insight'ı İKİ KEZ görür ve teslimat kayıtları
     * çiftlenir. Gölge modun amacı kararları karşılaştırmak, yan etki üretmek değil.
     */
    private void dispatch(UUID appId, FunnelDecision decision, Map<String, String> event, String source) {
        if (decision.type() != FunnelDecision.Type.FUNNEL_COMPLETED
                && decision.type() != FunnelDecision.Type.FUNNEL_TIMEOUT) {
            return;
        }
        if (properties.dryRun()) {
            log.debug("dry-run: dispatch atlandı — {}", decision.toDiffLine());
            return;
        }

        try {
            dispatchClient.dispatch(new TriggerContextDto(
                    decision.funnelId(), decision.deviceId(), appId.toString(),
                    decision.ts(), decision.stepsCompleted(), decision.totalSteps(),
                    decision.type() == FunnelDecision.Type.FUNNEL_TIMEOUT ? "funnel_timeout" : "funnel_completed",
                    decision.screen(), source, decision.gclData()));
        } catch (Exception e) {
            // Realtime erişilemezse funnel durumu zaten temizlendi; insight kaybolur.
            // Cutover'da Redis Pub/Sub'a geçilince bu tek nokta hatası da kalkacak (§3.4).
            log.error("Dispatch başarısız — funnel={} device={}: {}",
                    decision.funnelId(), decision.deviceId(), e.getMessage());
        }
    }

    /**
     * Node'daki {@code appeared} özel durumu.
     *
     * <p>Tek adımlı, {@code screen_visit} modundaki ve ilk adımı bu ekranla eşleşen funnel'ların
     * <b>cihaz bazlı</b> dedup anahtarı silinir. Amaç: kullanıcı ekrana her yeniden girdiğinde
     * funnel'ın tekrar tetiklenebilmesi ("ekran ziyareti" semantiği). Anahtar silinmezse
     * cooldown süresi dolana kadar bir daha tetiklenmez.
     *
     * <p>Dikkat: yalnız {@code appeared} eventinde çalışır — {@code dwell}/{@code disappeared}
     * temizlemez.
     */
    @SuppressWarnings("unchecked")
    private void clearVisitFiredOnAppear(List<Map<String, Object>> funnels, String deviceId, String screen) {
        for (Map<String, Object> funnel : funnels) {
            List<Map<String, Object>> steps = (List<Map<String, Object>>) funnel.get("steps");
            if (steps == null || steps.size() != 1) {
                continue;
            }
            if (!"screen_visit".equals(funnel.get("triggerMode"))) {
                continue;
            }
            Map<String, Object> firstStep = steps.get(0);
            if (!"sdk".equals(firstStep.get("source")) || !stepMatcher.screenMatches(firstStep, screen)) {
                continue;
            }
            String key = stateStore.visitKey(String.valueOf(funnel.get("id")), deviceId, null);
            if (stateStore.exists(key)) {
                stateStore.delete(key);
                log.info("appeared: funnel_visit_fired temizlendi — funnel={} device={} screen={}",
                        funnel.get("id"), deviceId, screen);
            }
        }
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    private static long parseLong(String raw, long fallback) {
        try {
            return raw == null || raw.isEmpty() ? fallback : (long) Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
