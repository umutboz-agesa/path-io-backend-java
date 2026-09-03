package tr.com.agesa.appinsight.realtime.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient.DataPushRequest;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient.DispatchResult;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient.ForceClearOptoutRequest;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient.NotifyResult;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient.SendManualRequest;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient.SendResult;
import tr.com.agesa.appinsight.realtime.client.TriggerContextDto;
import tr.com.agesa.appinsight.realtime.gateway.SdkConnectionManager;
import tr.com.agesa.appinsight.realtime.service.InsightEngine;
import tr.com.agesa.appinsight.realtime.service.PushService;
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
    private final PushService pushService;
    private final SdkConnectionManager connectionManager;

    public InternalDispatchController(InsightEngine insightEngine,
                                      PushService pushService,
                                      SdkConnectionManager connectionManager) {
        this.insightEngine = insightEngine;
        this.pushService = pushService;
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

    @PostMapping("/internal/force-clear-optout")
    public NotifyResult forceClearOptout(@RequestBody ForceClearOptoutRequest request) {
        int notified = pushService.forceClearOptout(request.appId(), request.insightIds());
        log.info("force_clear_optout — app={} insight={} bildirilen={}",
                request.appId(), request.insightIds().size(), notified);
        return new NotifyResult(notified);
    }

    @PostMapping("/internal/send-manual")
    public SendResult sendManual(@RequestBody SendManualRequest request) {
        var result = insightEngine.sendManual(
                java.util.UUID.fromString(request.appId()),
                java.util.UUID.fromString(request.insightId()),
                request.target());
        return new SendResult(result.get("sent"), result.get("failed"));
    }

    @PostMapping("/internal/data-push")
    public SendResult dataPush(@RequestBody DataPushRequest request) {
        int sent = pushService.sendDataPush(request.appId(), request.event(), request.data(), request.target());
        return new SendResult(sent, 0);
    }
}
