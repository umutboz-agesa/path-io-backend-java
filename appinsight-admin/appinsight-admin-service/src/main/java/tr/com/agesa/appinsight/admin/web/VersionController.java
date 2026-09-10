package tr.com.agesa.appinsight.admin.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code GET /api/version} — {@code api/server.ts}'deki sürüm ucunun karşılığı.
 *
 * <p><b>{@code /api/v1} ALTINDA DEĞİL.</b> Node'da da öyle: sürüm bilgisi API sürümünden
 * bağımsız olmalı ki sürüm atlarken de aynı adresten okunabilsin.
 *
 * <p>Alan sırası Node'daki nesne sırasıyla aynı tutuldu ({@code api}, {@code backend},
 * {@code env}) — parite karşılaştırması yanıtı bayt bayt diff'liyor, alan sırası da farka
 * girer. Bu yüzden {@link LinkedHashMap}, {@code Map.of} değil.
 *
 * <p>Değerler yapılandırmadan geliyor; varsayılanlar Node'un döndürdüğü değerlerle aynı,
 * böylece paralel çalışma sırasında iki sistem bu uçta ayrışmaz.
 */
@RestController
public class VersionController {

    private final String apiVersion;
    private final String backendVersion;
    private final String environment;

    public VersionController(
            @Value("${appinsight.version.api:v1}") String apiVersion,
            @Value("${appinsight.version.backend:1.0.0}") String backendVersion,
            @Value("${appinsight.version.env:development}") String environment) {
        this.apiVersion = apiVersion;
        this.backendVersion = backendVersion;
        this.environment = environment;
    }

    @GetMapping("/api/version")
    public Map<String, String> version() {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("api", apiVersion);
        body.put("backend", backendVersion);
        body.put("env", environment);
        return body;
    }
}
