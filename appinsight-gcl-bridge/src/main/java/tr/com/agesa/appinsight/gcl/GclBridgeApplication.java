package tr.com.agesa.appinsight.gcl;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import tr.com.agesa.appinsight.common.filter.FilterEvaluator;

@SpringBootApplication
public class GclBridgeApplication {

    public static void main(String[] args) {
        SpringApplication.run(GclBridgeApplication.class, args);
    }

    /** Ortak kütüphanedeki filtre motoru Spring'e bağımlı değil — burada kaydediliyor. */
    @Bean
    public FilterEvaluator filterEvaluator() {
        return new FilterEvaluator();
    }
}
