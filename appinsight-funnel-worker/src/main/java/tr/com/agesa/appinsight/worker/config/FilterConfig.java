package tr.com.agesa.appinsight.worker.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tr.com.agesa.appinsight.common.filter.FilterEvaluator;

/** {@link FilterEvaluator} ortak kütüphanede ve Spring'e bağımlı değil — burada kaydediliyor. */
@Configuration
public class FilterConfig {

    @Bean
    public FilterEvaluator filterEvaluator() {
        return new FilterEvaluator();
    }
}
