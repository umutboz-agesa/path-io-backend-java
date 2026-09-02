package tr.com.agesa.appinsight.realtime.client;

import java.util.Map;

/**
 * Funnel tamamlandığında matcher'dan realtime servisine geçen bağlam.
 *
 * <p>Alan adları {@code shared/types/engine.types.ts → TriggerContext} ile aynı; bu nesne
 * {@code insight_deliveries.trigger_ctx} kolonuna JSON olarak yazılıyor ve funnel geçmişi
 * ekranı bunu okuyor.
 */
public record TriggerContextDto(
        String funnelId,
        String deviceId,
        String appId,
        long completedAt,
        int stepsCompleted,
        int totalSteps,
        String triggerReason,
        String screenName,
        String source,
        Map<String, Object> gclPayloads
) {
}
