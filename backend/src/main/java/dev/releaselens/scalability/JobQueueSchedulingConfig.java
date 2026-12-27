package dev.releaselens.scalability;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "releaselens.scalability.job-queue.enabled", havingValue = "true", matchIfMissing = true)
class JobQueueSchedulingConfig {
}
