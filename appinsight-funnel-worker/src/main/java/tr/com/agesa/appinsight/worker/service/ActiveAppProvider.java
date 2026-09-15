package tr.com.agesa.appinsight.worker.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tr.com.agesa.appinsight.worker.config.WorkerProperties;

import java.util.List;

/**
 * Worker'ın dinleyeceği app listesi — SDK ve GCL tüketicilerinin ORTAK kaynağı.
 *
 * <p>Yapılandırmada {@code appinsight.worker.app-ids} verilmişse o kullanılır; verilmemişse
 * <b>DB'den etkin app'ler keşfedilir</b>. Node de böyle yapıyor ({@code index.ts} →
 * {@code appService.listActive()}), yani bu davranış paritenin parçası. Ayrıca taşınabilirlik
 * için şart: her ortama elle UUID listesi yazmak gerekmiyor.
 *
 * <p>Liste <b>bir kez</b> çözülür ve önbelleklenir — iki tüketici aynı listeyi görmeli, aksi
 * hâlde biri bir app'i dinlerken diğeri dinlemez. Yeni app eklendiğinde worker yeniden
 * başlatılmalı (Node'da da öyle).
 */
@Component
public class ActiveAppProvider {

    private static final Logger log = LoggerFactory.getLogger(ActiveAppProvider.class);

    private final JdbcTemplate jdbcTemplate;
    private final WorkerProperties properties;

    private volatile List<String> cached;

    public ActiveAppProvider(JdbcTemplate jdbcTemplate, WorkerProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
    }

    public synchronized List<String> appIds() {
        if (cached != null) {
            return cached;
        }
        if (!properties.appIds().isEmpty()) {
            cached = properties.appIds();
            return cached;
        }
        try {
            cached = jdbcTemplate.queryForList(
                    "SELECT id FROM apps WHERE is_active = true", String.class);
            log.info("app-ids yapılandırılmamış — DB'den {} etkin app keşfedildi", cached.size());
        } catch (Exception e) {
            log.error("Etkin app listesi DB'den okunamadı: {}", e.getMessage());
            cached = List.of();
        }
        return cached;
    }
}
