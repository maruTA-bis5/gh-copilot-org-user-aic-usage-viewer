package io.github.marutabis5.copilotviewer.infrastructure.github;

import jakarta.enterprise.concurrent.ManagedExecutorDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.util.Optional;

/**
 * Declares separate virtual-thread {@code ManagedExecutorService} definitions for
 * coordinator orchestration and leaf GitHub API tasks, and centralises validation
 * of concurrency configuration.
 *
 * <p>Both definitions specify an explicit {@code maxAsync} because omitting it
 * ({@code -1}) causes WildFly to apply {@code availableProcessors() * 2} as a finite
 * cap, which can throttle {@code github.api.maxConcurrency} and starve nested
 * parent-to-child execution when coordinator and leaf tasks share a pool.</p>
 */
@ApplicationScoped
@ManagedExecutorDefinition(
        name = GitHubApiConcurrencyConfig.COORDINATOR_EXECUTOR_JNDI_NAME,
        virtual = true,
        maxAsync = GitHubApiConcurrencyConfig.COORDINATOR_MAX_ASYNC
)
@ManagedExecutorDefinition(
        name = GitHubApiConcurrencyConfig.EXECUTOR_JNDI_NAME,
        virtual = true,
        maxAsync = GitHubApiConcurrencyConfig.LEAF_MAX_ASYNC
)
public class GitHubApiConcurrencyConfig {

    public static final String COORDINATOR_EXECUTOR_JNDI_NAME =
            "java:app/concurrent/GitHubApiCoordinatorExecutor";
    public static final String EXECUTOR_JNDI_NAME = "java:app/concurrent/GitHubApiExecutor";
    public static final int COORDINATOR_MAX_ASYNC = 64;
    public static final int LEAF_MAX_ASYNC = 128;
    public static final String MAX_CONCURRENCY_PROPERTY = "github.api.maxConcurrency";
    public static final int DEFAULT_MAX_CONCURRENCY = 6;

    private static final Logger LOG = Logger.getLogger(GitHubApiConcurrencyConfig.class);
    private static final int MIN_POOL_SIZE = 16;

    /**
     * Parses and validates a raw {@code github.api.maxConcurrency} config value.
     * Returns {@value #DEFAULT_MAX_CONCURRENCY} when unset, blank, non-numeric, or non-positive.
     */
    public static int resolveMaxConcurrency(String rawValue) {
        if (rawValue == null) {
            return DEFAULT_MAX_CONCURRENCY;
        }
        String trimmed = rawValue.trim();
        if (trimmed.isEmpty()) {
            LOG.warnf("Blank %s value; falling back to default %d",
                    MAX_CONCURRENCY_PROPERTY, DEFAULT_MAX_CONCURRENCY);
            return DEFAULT_MAX_CONCURRENCY;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(trimmed);
        } catch (NumberFormatException ex) {
            LOG.warnf("Invalid %s value '%s'; falling back to default %d",
                    MAX_CONCURRENCY_PROPERTY, trimmed, DEFAULT_MAX_CONCURRENCY);
            return DEFAULT_MAX_CONCURRENCY;
        }
        return validateMaxConcurrency(parsed);
    }

    /**
     * Validates a numeric {@code github.api.maxConcurrency} value.
     * Values {@code <= 0} fall back to {@value #DEFAULT_MAX_CONCURRENCY}.
     */
    public static int validateMaxConcurrency(int value) {
        if (value <= 0) {
            LOG.warnf("Invalid %s value %d (must be >= 1); falling back to default %d",
                    MAX_CONCURRENCY_PROPERTY, value, DEFAULT_MAX_CONCURRENCY);
            return DEFAULT_MAX_CONCURRENCY;
        }
        return value;
    }

    /**
     * Reads and validates {@value #MAX_CONCURRENCY_PROPERTY} via MicroProfile Config.
     */
    public static int resolveMaxConcurrencyFromConfig() {
        Optional<String> value = ConfigProvider.getConfig()
                .getOptionalValue(MAX_CONCURRENCY_PROPERTY, String.class);
        return value.map(GitHubApiConcurrencyConfig::resolveMaxConcurrency)
                .orElse(DEFAULT_MAX_CONCURRENCY);
    }

    /**
     * Computes a RESTEasy HTTP client connection pool size with headroom above
     * the configured concurrency limit so pooling never bottlenecks parallel requests.
     */
    public static int resolvePoolSize(int maxConcurrency) {
        int safeConcurrency = validateMaxConcurrency(maxConcurrency);
        long scaled = Math.max(MIN_POOL_SIZE, (long) safeConcurrency * 2L);
        return (int) Math.min(scaled, Integer.MAX_VALUE);
    }
}
