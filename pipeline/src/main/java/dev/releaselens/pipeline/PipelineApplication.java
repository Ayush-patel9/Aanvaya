package dev.releaselens.pipeline;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.util.backoff.FixedBackOff;

import java.util.Set;

@SpringBootApplication
@EnableScheduling
public class PipelineApplication {
    public static void main(String[] args) {
        SpringApplication.run(PipelineApplication.class, args);
    }

    @Bean
    DefaultErrorHandler pipelineKafkaErrors(Environment environment) {
        String role = environment.getRequiredProperty("releaselens.pipeline.role");
        if (!Set.of("telemetry", "changes", "regression", "rca", "dependencies", "investigation", "knowledge").contains(role)) {
            throw new IllegalArgumentException("Pipeline role must be telemetry, changes, regression, rca, dependencies, investigation, or knowledge");
        }
        return new DefaultErrorHandler(new FixedBackOff(5_000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }
}
