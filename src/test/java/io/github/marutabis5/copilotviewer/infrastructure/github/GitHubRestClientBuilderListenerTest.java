package io.github.marutabis5.copilotviewer.infrastructure.github;

import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.spi.ConfigProviderResolver;
import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GitHubRestClientBuilderListenerTest {

    @Test
    void onNewBuilder_configuresPoolPropertiesFromConfig() {
        Config config = mock(Config.class);
        when(config.getOptionalValue(GitHubApiConcurrencyConfig.MAX_CONCURRENCY_PROPERTY, String.class))
                .thenReturn(Optional.of("10"));
        ConfigProviderResolver resolver = mock(ConfigProviderResolver.class);
        when(resolver.getConfig()).thenReturn(config);

        ConfigProviderResolver.setInstance(resolver);
        try {
            RestClientBuilder builder = mock(RestClientBuilder.class);
            new GitHubRestClientBuilderListener().onNewBuilder(builder);

            verify(builder).property("resteasy.connectionPoolSize", 20);
            verify(builder).property("resteasy.maxPooledPerRoute", 20);
        } finally {
            ConfigProviderResolver.setInstance(null);
        }
    }

    @Test
    void onNewBuilder_fallsBackSafelyOnInvalidConfig() {
        Config config = mock(Config.class);
        when(config.getOptionalValue(GitHubApiConcurrencyConfig.MAX_CONCURRENCY_PROPERTY, String.class))
                .thenReturn(Optional.of("0"));
        ConfigProviderResolver resolver = mock(ConfigProviderResolver.class);
        when(resolver.getConfig()).thenReturn(config);

        ConfigProviderResolver.setInstance(resolver);
        try {
            RestClientBuilder builder = mock(RestClientBuilder.class);
            new GitHubRestClientBuilderListener().onNewBuilder(builder);

            verify(builder).property("resteasy.connectionPoolSize", 16);
            verify(builder).property("resteasy.maxPooledPerRoute", 16);
        } finally {
            ConfigProviderResolver.setInstance(null);
        }
    }
}
