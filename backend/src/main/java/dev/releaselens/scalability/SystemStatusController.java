package dev.releaselens.scalability;

import java.util.List;
import dev.releaselens.reliability.LatencyMetrics;
import dev.releaselens.resilience.CircuitBreaker;
import dev.releaselens.resilience.CircuitBreakerRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/system")
class SystemStatusController {
    private final String instanceId;
    private final CircuitBreakerRegistry breakers;
    private final BackgroundJobService jobs;
    private final LatencyMetrics latency;

    SystemStatusController(
            @Value("${releaselens.scalability.instance-id:api-local}") String instanceId,
            CircuitBreakerRegistry breakers,
            BackgroundJobService jobs,
            LatencyMetrics latency) {
        this.instanceId = instanceId;
        this.breakers = breakers;
        this.jobs = jobs;
        this.latency = latency;
    }

    record SystemStatus(
            String instanceId,
            boolean stateless,
            List<CircuitBreaker.Snapshot> circuitBreakers,
            BackgroundJobService.QueueStats jobQueue,
            LatencyMetrics.Snapshot latency) {
    }

    @GetMapping("/status")
    SystemStatus status() {
        return new SystemStatus(instanceId, true, breakers.snapshots(), jobs.stats(), latency.snapshot());
    }
}
