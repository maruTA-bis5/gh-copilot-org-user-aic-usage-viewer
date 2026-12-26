package io.github.marutabis5.copilotviewer.infrastructure.github;

import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.eclipse.microprofile.rest.client.spi.RestClientBuilderListener;
import org.jboss.logging.Logger;

/**
 * Configures the RESTEasy HTTP connection pool size for MicroProfile REST Client
 * instances so concurrent GitHub API calls are not throttled by pool limits.
 */
public class GitHubRestClientBuilderListener implements RestClientBuilderListener {

    private static final Logger LOG = Logger.getLogger(GitHubRestClientBuilderListener.class);

    @Override
    public void onNewBuilder(RestClientBuilder builder) {
        int maxConcurrency = GitHubApiConcurrencyConfig.resolveMaxConcurrencyFromConfig();
        applyPoolProperties(builder, maxConcurrency);
    }

    void applyPoolProperties(RestClientBuilder builder, int maxConcurrency) {
        int poolSize = GitHubApiConcurrencyConfig.resolvePoolSize(maxConcurrency);
        // Passed as Integer so RestClientBuilderImpl invokes ResteasyClientBuilder#connectionPoolSize(int)
        // and ResteasyClientBuilder#maxPooledPerRoute(int) reflectively.
        builder.property("resteasy.connectionPoolSize", poolSize);
        builder.property("resteasy.maxPooledPerRoute", poolSize);
        LOG.debugf("Configured REST client pool: connectionPoolSize=%d, maxPooledPerRoute=%d (maxConcurrency=%d)",
                poolSize, poolSize, maxConcurrency);
    }
}
