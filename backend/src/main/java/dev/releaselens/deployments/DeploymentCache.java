package dev.releaselens.deployments;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import dev.releaselens.deployments.DeploymentHistory.Deployment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Component
class DeploymentCache {
    private static final Logger LOG = LoggerFactory.getLogger(DeploymentCache.class);
    private static final TypeReference<List<Deployment>> DEPLOYMENTS = new TypeReference<>() {};
    private static final Duration TTL = Duration.ofMinutes(1);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean enabled;

    DeploymentCache(StringRedisTemplate redis, ObjectMapper json,
            @Value("${releaselens.deployment-cache-enabled}") boolean enabled) {
        this.redis = redis;
        this.json = json;
        this.enabled = enabled;
    }

    boolean enabled() {
        return enabled;
    }

    List<Deployment> recent(UUID project, long revision, Supplier<List<Deployment>> load) {
        // A new rollout makes older revisions unreachable, even if a stale reader writes afterwards.
        String key = "aanvaya:deployments:v2:" + project + ":" + revision;
        try {
            String value = redis.opsForValue().get(key);
            if (value != null) {
                List<Deployment> cached = json.readValue(value, DEPLOYMENTS);
                if (cached != null) return cached;
            }
        } catch (DataAccessException unavailable) {
            LOG.debug("Deployment cache unavailable", unavailable);
            return load.get();
        } catch (JacksonException invalid) {
            LOG.debug("Deployment cache entry could not be read", invalid);
        }

        List<Deployment> deployments = load.get();
        try {
            redis.opsForValue().set(key, json.writeValueAsString(deployments), TTL);
        } catch (DataAccessException | JacksonException failure) {
            LOG.debug("Deployment cache entry could not be written", failure);
        }
        return deployments;
    }
}
