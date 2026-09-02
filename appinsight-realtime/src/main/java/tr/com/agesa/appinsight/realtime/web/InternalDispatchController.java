package tr.com.agesa.appinsight.realtime.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient.DispatchResult;
import tr.com.agesa.appinsight.realtime.client.TriggerContextDto;
import tr.com.agesa.appinsight.realtime.gateway.SdkConnectionManager;
import tr.com.agesa.appinsight.realtime.service.InsightEngine;
import tr.com.agesa.appinsight.realtime.service.TriggerContext;

/**
 * Servisler arası dispatch ucu — dışarıya açılmaz, yalnız funnel-worker çağırır.
 *
 * <p>Node'da bu bir HTTP ucu DEĞİL: funnelMatcher aynı process içinde
 * {@code insightEngine.evaluate()} çağırıyor. Mini-service'e bölününce süreç sınırı araya
 * girdiği için çağrı ağ üzerinden yapılıyor — davranış aynı, taşıyıcı farklı.
 */
@RestController
public class InternalDispatchController {

    private static final Logger log = LoggerFactory.getLogger(InternalDispatchController.class);

    private final InsightEngine insightEngine;
    private final SdkConnectionManager connectionManager;

    public InternalDispatchController(InsightEngine insightEngine, SdkConnectionManager connectionManager) {
        this.insightEngine = insightEngine;
        this.connectionManager = connectionManager;
    }

    @PostMapping("/internal/dispatch")
    public DispatchResult dispatch(@RequestBody TriggerContextDto dto) {
        log.info("dispatch — funnel={} device={} reason={}", dto.funnelId(), dto.deviceId(), dto.triggerReason());

        boolean connected = connectionManager.get(dto.deviceId()) != null;
        insightEngine.evaluate(new TriggerContext(
                dto.funnelId(), dto.deviceId(), dto.appId(), dto.completedAt(),
                dto.stepsCompleted(), dto.totalSteps(), dto.triggerReason(),
                dto.screenName(), dto.source(), dto.gclPayloads()));

        // evaluate() kaç insight gönderdiğini döndürmüyor (Node'da da öyle);
        // burada yalnız cihazın bağlı olup olmadığı bilgisi taşınıyor.
        return new DispatchResult(1, connected ? 1 : 0);
    }
}
