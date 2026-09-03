package tr.com.agesa.appinsight.admin.web;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tr.com.agesa.appinsight.admin.client.dto.DataResponse;
import tr.com.agesa.appinsight.admin.client.dto.InsightDeliveryDto;
import tr.com.agesa.appinsight.admin.client.dto.InsightDto;
import tr.com.agesa.appinsight.admin.client.dto.InsightRequest;
import tr.com.agesa.appinsight.admin.service.InsightService;
import tr.com.agesa.appinsight.realtime.client.RealtimeDispatchClient;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * {@code /api/v1/apps/:appId/insights} — Node'daki {@code insightsRoutes} karşılığı.
 *
 * <p>{@code send} ve {@code data-push} uçları WS gönderimini realtime servisine devreder
 * (Feign). Bağlantı haritası orada olduğu için push yalnız o servisten yapılabilir.
 */
@RestController
@RequestMapping("/api/v1")
public class InsightController {

    private final InsightService insightService;
    private final RealtimeDispatchClient realtimeClient;

    public InsightController(InsightService insightService, RealtimeDispatchClient realtimeClient) {
        this.insightService = insightService;
        this.realtimeClient = realtimeClient;
    }

    /**
     * Operatörün elle push'u. Hedef verilmezse {@code {"type":"all"}} — yani o an BAĞLI
     * tüm cihazlar (kayıtlı tüm cihazlar değil).
     */
    @PostMapping("/apps/{appId}/insights/{id}/send")
    @SuppressWarnings("unchecked")
    public Map<String, Object> send(@PathVariable UUID appId,
                                    @PathVariable UUID id,
                                    @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> target = body == null ? null : (Map<String, Object>) body.get("target");
        var result = realtimeClient.sendManual(
                new RealtimeDispatchClient.SendManualRequest(appId.toString(), id.toString(), target));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("success", true);
        response.put("sent", result.sent());
        response.put("failed", result.failed());
        return response;
    }

    /** Insight kaydetmeden anlık data push. */
    @PostMapping("/apps/{appId}/data-push")
    @SuppressWarnings("unchecked")
    public Map<String, Object> dataPush(@PathVariable UUID appId, @RequestBody Map<String, Object> body) {
        String event = (String) body.get("event");
        if (event == null || event.isEmpty() || !(body.get("data") instanceof Map)) {
            throw new tr.com.agesa.appinsight.common.error.AppException(
                    "VALIDATION_ERROR", "Validation failed", 400, null);
        }
        var result = realtimeClient.dataPush(new RealtimeDispatchClient.DataPushRequest(
                appId.toString(), event,
                (Map<String, Object>) body.get("data"),
                (Map<String, Object>) body.get("target")));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("success", true);
        response.put("sent", result.sent());
        return response;
    }

    @GetMapping("/apps/{appId}/insights")
    public DataResponse<InsightDto> list(@PathVariable UUID appId) {
        return DataResponse.of(insightService.list(appId));
    }

    @PostMapping("/apps/{appId}/insights")
    public ResponseEntity<InsightDto> create(@PathVariable UUID appId, @RequestBody InsightRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(insightService.create(appId, request));
    }

    @GetMapping("/apps/{appId}/insights/{id}")
    public InsightDto get(@PathVariable UUID appId, @PathVariable UUID id) {
        return insightService.get(appId, id);
    }

    @PatchMapping("/apps/{appId}/insights/{id}")
    public InsightDto update(@PathVariable UUID appId,
                             @PathVariable UUID id,
                             @RequestBody(required = false) Map<String, Object> body) {
        return insightService.update(appId, id, body == null ? Map.of() : body);
    }

    @DeleteMapping("/apps/{appId}/insights/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID appId, @PathVariable UUID id) {
        insightService.delete(appId, id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/apps/{appId}/insights/{id}/deliveries")
    public DataResponse<InsightDeliveryDto> deliveries(@PathVariable UUID appId, @PathVariable UUID id) {
        return DataResponse.of(insightService.deliveries(appId, id));
    }
}
