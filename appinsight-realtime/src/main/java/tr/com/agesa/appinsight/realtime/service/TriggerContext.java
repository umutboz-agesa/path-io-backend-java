package tr.com.agesa.appinsight.realtime.service;

import java.util.Map;

/**
 * {@code shared/types/engine.types.ts → TriggerContext} karşılığı.
 *
 * <p>Funnel tamamlandığında matcher'dan insightEngine'e geçen bağlam. Aynı nesne
 * {@code insight_deliveries.trigger_ctx} kolonuna JSON olarak yazılır — funnel geçmişi
 * ekranı bunu okuyor, alan adları korunmalı.
 */
public record TriggerContext(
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
