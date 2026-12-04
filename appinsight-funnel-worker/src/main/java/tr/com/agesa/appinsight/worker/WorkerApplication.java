package tr.com.agesa.appinsight.worker;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.cloud.openfeign.EnableFeignClients;

@EnableScheduling   // ExtEventRetention'ın @Scheduled'ı olmadan sessizce hiç çalışmıyor
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableFeignClients(basePackages = "tr.com.agesa.appinsight.realtime.client")
public class WorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(WorkerApplication.class, args);
    }
}
