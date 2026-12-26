package io.github.marutabis5.copilotviewer.infrastructure.github;

import io.github.marutabis5.copilotviewer.service.CopilotUsageService;
import jakarta.annotation.Resource;
import jakarta.enterprise.concurrent.ManagedExecutorDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class GitHubApiConcurrencyConfigTest {

    @Test
    void managedExecutorDefinitions_areSeparatedWithExplicitVirtualCaps() {
        ManagedExecutorDefinition[] definitions =
                GitHubApiConcurrencyConfig.class.getAnnotationsByType(ManagedExecutorDefinition.class);

        assertThat(definitions).hasSize(2);

        Map<String, ManagedExecutorDefinition> byName = Arrays.stream(definitions)
                .collect(Collectors.toMap(ManagedExecutorDefinition::name, def -> def));

        assertThat(byName).containsOnlyKeys(
                GitHubApiConcurrencyConfig.COORDINATOR_EXECUTOR_JNDI_NAME,
                GitHubApiConcurrencyConfig.EXECUTOR_JNDI_NAME);

        ManagedExecutorDefinition coordinator =
                byName.get(GitHubApiConcurrencyConfig.COORDINATOR_EXECUTOR_JNDI_NAME);
        assertThat(coordinator.virtual()).isTrue();
        assertThat(coordinator.maxAsync())
                .isEqualTo(GitHubApiConcurrencyConfig.COORDINATOR_MAX_ASYNC)
                .isPositive()
                .isGreaterThanOrEqualTo(32);

        ManagedExecutorDefinition leaf =
                byName.get(GitHubApiConcurrencyConfig.EXECUTOR_JNDI_NAME);
        assertThat(leaf.virtual()).isTrue();
        assertThat(leaf.maxAsync())
                .isEqualTo(GitHubApiConcurrencyConfig.LEAF_MAX_ASYNC)
                .isPositive()
                .isGreaterThanOrEqualTo(coordinator.maxAsync());
    }

    @Test
    void executorResourceLookups_useSeparateCoordinatorAndLeafExecutors() throws NoSuchFieldException {
        Field serviceField = CopilotUsageService.class.getDeclaredField("managedExecutorService");
        Field repoField = GitHubApiUsageRepository.class.getDeclaredField("managedExecutorService");

        assertThat(serviceField.getAnnotation(Resource.class).lookup())
                .isEqualTo(GitHubApiConcurrencyConfig.COORDINATOR_EXECUTOR_JNDI_NAME);
        assertThat(repoField.getAnnotation(Resource.class).lookup())
                .isEqualTo(GitHubApiConcurrencyConfig.EXECUTOR_JNDI_NAME);
        assertThat(serviceField.getAnnotation(Resource.class).lookup())
                .isNotEqualTo(repoField.getAnnotation(Resource.class).lookup());
    }

    @Test
    void resolveMaxConcurrency_returnsDefaultWhenNull() {
        assertThat(GitHubApiConcurrencyConfig.resolveMaxConcurrency(null))
                .isEqualTo(GitHubApiConcurrencyConfig.DEFAULT_MAX_CONCURRENCY);
    }

    @ParameterizedTest
    @CsvSource({
            "1, 1",
            "6, 6",
            "' 12 ', 12"
    })
    void resolveMaxConcurrency_parsesPositiveValues(String raw, int expected) {
        assertThat(GitHubApiConcurrencyConfig.resolveMaxConcurrency(raw)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "0", "-1", "-100", "abc", "2147483648"})
    void resolveMaxConcurrency_fallsBackToDefaultForInvalidValues(String raw) {
        assertThat(GitHubApiConcurrencyConfig.resolveMaxConcurrency(raw))
                .isEqualTo(GitHubApiConcurrencyConfig.DEFAULT_MAX_CONCURRENCY);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
    void validateMaxConcurrency_fallsBackToDefaultForNonPositiveValues(int value) {
        assertThat(GitHubApiConcurrencyConfig.validateMaxConcurrency(value))
                .isEqualTo(GitHubApiConcurrencyConfig.DEFAULT_MAX_CONCURRENCY);
    }

    @ParameterizedTest
    @CsvSource({
            "1, 16",
            "6, 16",
            "8, 16",
            "10, 20",
            "0, 16",
            "-3, 16"
    })
    void resolvePoolSize_providesHeadroomAboveConcurrencyLimit(int maxConcurrency, int expectedPoolSize) {
        assertThat(GitHubApiConcurrencyConfig.resolvePoolSize(maxConcurrency))
                .isEqualTo(expectedPoolSize);
    }

    @Test
    void resolvePoolSize_doesNotOverflowForLargeValues() {
        assertThat(GitHubApiConcurrencyConfig.resolvePoolSize(Integer.MAX_VALUE))
                .isEqualTo(Integer.MAX_VALUE);
    }
}
