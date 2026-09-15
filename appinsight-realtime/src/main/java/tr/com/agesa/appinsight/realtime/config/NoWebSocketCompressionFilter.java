package tr.com.agesa.appinsight.realtime.config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * WS el sıkışmasında {@code Sec-WebSocket-Extensions} istek başlığını GİZLER — böylece
 * Tomcat sıkıştırma ({@code permessage-deflate}) pazarlığı yapamaz.
 *
 * <h2>Neden gerekli — iOS SDK'yı bağlanamaz hale getiriyordu</h2>
 * iOS {@code URLSessionWebSocketTask} el sıkışmada her zaman {@code permessage-deflate}
 * istiyor. Tomcat bunu kabul edip yanıtta yankılıyor, iOS de bundan sonra <b>sıkıştırılmış</b>
 * çerçeve göndermeye başlıyordu. Sonuç: el sıkışma 101 ile başarılı görünüyor, ardından ilk
 * mesaj ({@code sdk_init}) sunucuya <b>hiç ulaşmadan</b> bağlantı düşüyordu.
 *
 * <p>Belirti aldatıcıydı: SDK tarafında {@code NSPOSIXErrorDomain Code=57 "Socket is not
 * connected"} ve saniyede bir yeniden bağlanma; sunucu log'unda ise <b>hiçbir iz yok</b>,
 * çünkü mesaj işleyiciye hiç gelmiyor. Bağlantı sayısı yalnız soket düzeyinde görülebiliyordu.
 *
 * <h2>Node neden etkilenmiyordu</h2>
 * Node'un {@code ws} kütüphanesinde sunucu varsayılanı {@code perMessageDeflate: false} ve
 * {@code wsServer.ts} bunu açmıyor — Node sıkıştırmayı hiç pazarlık etmiyor. Bu davranışı
 * korumak paritenin parçası.
 *
 * <h2>Neden filtre — Spring'in el sıkışma kancası yetmedi</h2>
 * {@code DefaultHandshakeHandler.filterRequestedExtensions} boş liste döndürse bile Tomcat
 * eklentiyi yine yankılıyor: pazarlığı Spring değil, Tomcat'in kendi yükseltme katmanı
 * ({@code UpgradeUtil}) yapıyor ve Spring'in seçimi oraya ulaşmıyor. Tomcat'te bunu kapatan
 * bir yapılandırma anahtarı da yok. Başlığı istekten kaldırmak, pazarlığın gerçekleştiği
 * katmandan önce devreye giren tek güvenilir yol.
 *
 * <p>Bu, isteği reddetmek DEĞİLDİR: el sıkışma normal biçimde 101 ile tamamlanır, yalnız
 * yanıtta {@code Sec-WebSocket-Extensions} yer almaz — RFC 6455'e göre istemci o zaman
 * sıkıştırma kullanmaz.
 */
@Configuration
public class NoWebSocketCompressionFilter {

    private static final String EXTENSIONS_HEADER = "sec-websocket-extensions";

    @Bean
    public FilterRegistrationBean<Filter> stripWebSocketExtensions() {
        FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new StripExtensionsFilter());
        registration.addUrlPatterns("/sdk", "/portal");
        // El sıkışma yükseltmesinden ÖNCE çalışmalı.
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.setName("stripWebSocketExtensions");
        return registration;
    }

    private static final class StripExtensionsFilter implements Filter {
        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            if (request instanceof HttpServletRequest http) {
                chain.doFilter(new ExtensionlessRequest(http), response);
            } else {
                chain.doFilter(request, response);
            }
        }
    }

    /** {@code Sec-WebSocket-Extensions} başlığını yok sayan istek sarmalayıcısı. */
    private static final class ExtensionlessRequest extends HttpServletRequestWrapper {

        ExtensionlessRequest(HttpServletRequest request) {
            super(request);
        }

        private static boolean hidden(String name) {
            return name != null && EXTENSIONS_HEADER.equalsIgnoreCase(name);
        }

        @Override
        public String getHeader(String name) {
            return hidden(name) ? null : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return hidden(name) ? Collections.emptyEnumeration() : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            List<String> names = Collections.list(super.getHeaderNames())
                    .stream().filter(n -> !hidden(n)).toList();
            return Collections.enumeration(names);
        }
    }
}
