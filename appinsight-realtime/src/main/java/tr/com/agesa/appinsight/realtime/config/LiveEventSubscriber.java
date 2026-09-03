package tr.com.agesa.appinsight.realtime.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import tr.com.agesa.appinsight.realtime.gateway.PortalWebSocketHandler;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * funnel-worker'ın yayınladığı {@code live_events} kanalını dinler ve portal WS oturumlarına
 * iletir.
 *
 * <p>Node'da bu aktarım yoktu — eventService aynı process içinde portal bağlantılarına
 * doğrudan yazıyordu. Mini-service'e bölününce WS oturumları realtime'da, event işleme
 * worker'da kaldığı için araya Pub/Sub girdi. Portalin gördüğü mesaj aynı.
 *
 * <p><b>Not:</b> {@code MessageListenerAdapter} + anonim delege KULLANILMIYOR. Adapter hedef
 * metodu yansımayla arıyor ve anonim sınıfta bulamayıp {@code invoker is null} ile
 * patlıyordu — mesaj Redis'e ulaşsa bile portale iletilmiyordu. {@link MessageListener}
 * doğrudan uygulanınca yansıma devreden çıkıyor.
 */
@Configuration
public class LiveEventSubscriber {

    private static final Logger log = LoggerFactory.getLogger(LiveEventSubscriber.class);
    static final String CHANNEL = "live_events";

    @Bean
    public RedisMessageListenerContainer liveEventContainer(RedisConnectionFactory connectionFactory,
                                                            PortalWebSocketHandler portalHandler,
                                                            ObjectMapper objectMapper) {
        MessageListener listener = (message, pattern) -> {
            try {
                String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                Map<String, Object> event = objectMapper.readValue(payload, new TypeReference<>() {
                });
                String appId = String.valueOf(event.get("app_id"));
                int sent = portalHandler.broadcast(appId, event);
                log.debug("live_event iletildi — app={} portal_oturumu={}", appId, sent);
            } catch (Exception e) {
                log.warn("live_event iletilemedi: {}", e.getMessage());
            }
        };

        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(listener, new ChannelTopic(CHANNEL));
        return container;
    }
}
