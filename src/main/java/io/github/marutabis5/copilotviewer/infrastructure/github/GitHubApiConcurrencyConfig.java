package io.github.marutabis5.copilotviewer.infrastructure.github;

import jakarta.enterprise.concurrent.ManagedExecutorDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.util.Optional;

/**
 * Declares the virtual-thread {@code ManagedExecutorService} used for parallel
 * GitHub API calls and centralises validation of concurrency configuration.
 */
@ApplicationScoped
@ManagedExecutorDefinition(
        name = GitHubApiConcurrencyConfig.EXECUTOR_JNDI_NAME,
        virtual = true
)
public class GitHubApiConcurrencyConfig {

    public static final String EXECUTOR_JNDI_NAME = "java:app/concurrent/GitHubApiExecutor";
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
