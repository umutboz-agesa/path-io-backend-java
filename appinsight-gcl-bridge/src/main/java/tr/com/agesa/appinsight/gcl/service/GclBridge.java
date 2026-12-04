package tr.com.agesa.appinsight.gcl.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.gax.core.FixedCredentialsProvider;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.pubsub.v1.MessageReceiver;
import com.google.cloud.pubsub.v1.Subscriber;
import com.google.pubsub.v1.ProjectSubscriptionName;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.data.redis.connection.stream.StreamRecords;
import static org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import tr.com.agesa.appinsight.common.redis.RedisKeys;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code workers/gclBridge.ts} karşılığı — Google Cloud Pub/Sub'dan gelen logları normalize edip
 * {@code ext_events:{appId}} Redis stream'ine yazar. funnelMatcher'ın GCL tarafı bu stream'i okuyor.
 *
 * <h2>Ack sırası kritik</h2>
 * Mesaj stream'e yazılır yazılmaz {@code ack} edilir; sorgu isabet kaydı (gcl_query_hits)
 * <b>ack'ten sonra ve beklenmeden</b> yapılır. Node'daki yorum sebebi açıklıyor: hit yazımı
 * ack'i bloklarsa DB havuzu tükendiğinde Pub/Sub mesajları yeniden teslim etmeye başlar ve
 * fırtına oluşur. Hit kaydı kritik değil, teslimat kritik.
 *
 * <p>Normalize edilemeyen mesaj (jsonPayload yok ya da deviceId boş) <b>ack</b> edilir —
 * yeniden denemenin faydası yok. İşleme hatası ise {@code nack} ile yeniden teslime bırakılır.
 */
@Service
public class GclBridge {

    /** Akışta tutulacak yaklaşık mesaj sayısı — tüketici gerçek zamanlı okuyor, bu yalnız tampon. */
    private static final long STREAM_MAX_LEN = 50_000L;

    private static final Logger log = LoggerFactory.getLogger(GclBridge.class);

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redis;
    private final GclEventNormalizer normalizer;
    private final GclQueryHitRecorder hitRecorder;
    private final ObjectMapper objectMapper;
    private final List<Subscriber> subscribers = new ArrayList<>();

    public GclBridge(JdbcTemplate jdbcTemplate,
                     StringRedisTemplate redis,
                     GclEventNormalizer normalizer,
                     GclQueryHitRecorder hitRecorder,
                     ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.redis = redis;
        this.normalizer = normalizer;
        this.hitRecorder = hitRecorder;
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        List<Map<String, String>> integrations = jdbcTemplate.query("""
                SELECT id, app_id, config, credentials FROM integrations WHERE is_active = true
                """, (rs, i) -> Map.of(
                        "id", rs.getString("id"),
                        "appId", rs.getString("app_id"),
                        "config", rs.getString("config"),
                        "credentials", rs.getString("credentials")));

        if (integrations.isEmpty()) {
            log.info("gclBridge: aktif entegrasyon yok, başlatılmadı");
            return;
        }

        for (Map<String, String> integration : integrations) {
            Map<String, Object> config = parse(integration.get("config"));
            Map<String, Object> credentials = parse(integration.get("credentials"));

            String projectId = str(config.get("projectId"));
            String subscriptionName = str(config.get("subscriptionName"));
            if (isBlank(projectId) || isBlank(subscriptionName) || credentials.get("private_key") == null) {
                log.warn("gclBridge: entegrasyonda config/credentials eksik, atlanıyor — app={}",
                        integration.get("appId"));
                markStatus(integration.get("id"), "error",
                        "Missing projectId, subscriptionName or credentials");
                continue;
            }

            try {
                startSubscription(integration.get("appId"), projectId, subscriptionName, credentials);
                markStatus(integration.get("id"), "connected", null);
            } catch (Exception e) {
                log.error("gclBridge: entegrasyon başlatılamadı — app={}", integration.get("appId"), e);
                markStatus(integration.get("id"), "error", e.getMessage());
            }
        }
    }

    private void startSubscription(String appId, String projectId, String subscriptionName,
                                   Map<String, Object> credentials) throws Exception {
        GoogleCredentials googleCredentials = GoogleCredentials.fromStream(
                new ByteArrayInputStream(objectMapper.writeValueAsBytes(credentials)));

        MessageReceiver receiver = (message, consumer) -> {
            try {
                Map<String, Object> raw = objectMapper.readValue(
                        message.getData().toStringUtf8(), new TypeReference<>() {
                        });
                Map<String, String> event = normalizer.normalize(raw, appId);

                if (event == null) {
                    // Cihaza bağlanamayan log — yeniden denemenin faydası yok, ack'le.
                    consumer.ack();
                    return;
                }

                // MAXLEN ~ : Redis Streams kendiliğinden budamıyor, ACK'lenen mesaj da
                // akışta kalıyor. Sınır olmadan akış sonsuz büyür — bu kurulumda 143 günde
                // 293 MB'a ulaşmıştı. '~' yaklaşık budama: düğüm sınırında keser, çok ucuz.
                redis.opsForStream().add(
                        StreamRecords.mapBacked(new LinkedHashMap<>(event))
                                .withStreamKey(RedisKeys.extEvents(appId)),
                        XAddOptions.maxlen(STREAM_MAX_LEN).approximateTrimming(true));
                consumer.ack();

                // Ack'ten SONRA ve beklenmeden — bkz. sınıf açıklaması.
                try {
                    hitRecorder.record(appId, event, raw);
                } catch (Exception e) {
                    log.error("gclBridge: sorgu isabeti yazılamadı — app={} device={}",
                            appId, event.get("device_id"), e);
                }
            } catch (Exception e) {
                log.error("gclBridge: mesaj işlenemedi, nack", e);
                consumer.nack();
            }
        };

        Subscriber subscriber = Subscriber
                .newBuilder(ProjectSubscriptionName.of(projectId, subscriptionName), receiver)
                .setCredentialsProvider(FixedCredentialsProvider.create(googleCredentials))
                .setFlowControlSettings(com.google.api.gax.batching.FlowControlSettings.newBuilder()
                        .setMaxOutstandingElementCount(50L)   // Node: flowControl.maxMessages = 50
                        .build())
                .build();

        subscriber.addListener(new com.google.api.core.ApiService.Listener() {
            @Override
            public void failed(com.google.api.core.ApiService.State from, Throwable failure) {
                log.error("gclBridge: abonelik hatası — app={}", appId, failure);
            }
        }, Runnable::run);

        subscriber.startAsync().awaitRunning();
        subscribers.add(subscriber);
        log.info("gclBridge: abonelik başladı — app={} subscription={}", appId, subscriptionName);
    }

    @PreDestroy
    public void stop() {
        subscribers.forEach(s -> {
            try {
                s.stopAsync().awaitTerminated();
            } catch (Exception e) {
                log.warn("gclBridge: abonelik kapatılamadı: {}", e.getMessage());
            }
        });
    }

    private void markStatus(String integrationId, String status, String lastError) {
        jdbcTemplate.update(
                "UPDATE integrations SET status = ?, last_error = ?, updated_at = now() WHERE id = ?::uuid",
                status, lastError, integrationId);
    }

    private Map<String, Object> parse(String raw) {
        try {
            return raw == null ? new LinkedHashMap<>() : objectMapper.readValue(raw, new TypeReference<>() {
            });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }

    @SuppressWarnings("unused")
    private static String utf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
