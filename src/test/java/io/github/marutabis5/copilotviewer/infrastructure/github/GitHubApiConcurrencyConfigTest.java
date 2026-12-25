package io.github.marutabis5.copilotviewer.infrastructure.github;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class GitHubApiConcurrencyConfigTest {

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
