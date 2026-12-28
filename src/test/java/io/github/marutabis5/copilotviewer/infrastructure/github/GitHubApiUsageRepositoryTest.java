package io.github.marutabis5.copilotviewer.infrastructure.github;

import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.AiCreditUsageResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.BudgetDto;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.BudgetsResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotBillingResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotSeatDto;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotSeatsResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.SeatBreakdownDto;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.UsageItemDto;
import io.github.marutabis5.copilotviewer.service.GitHubApiException;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.math.BigDecimal;
import java.util.List;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link GitHubApiUsageRepository}.
 *
 * <p>Retry behaviour is provided by the MicroProfile Fault Tolerance
 * {@code @Retry} interceptor and is therefore not exercised here (no CDI
 * container in unit tests).  These tests focus on exception routing
 * (retryable vs. non-retryable status codes) and response mapping.</p>
 */
@ExtendWith(MockitoExtension.class)
class GitHubApiUsageRepositoryTest {

    @Mock
    io.github.marutabis5.copilotviewer.infrastructure.github.GitHubBillingClient billingClient;

    @InjectMocks
    GitHubApiUsageRepository repository;

    @BeforeEach
    void setUp() {
        // Self-reference needed for CDI proxy invocation in production;
        // in unit tests we point self at the plain instance (no @Retry applied).
        repository.self = repository;
        repository.initConcurrency();
    }

    // =========================================================================
    // fetchDayWithRetry – success path
    // =========================================================================

    @Test
    void fetchDay_success_on_first_attempt() {
        AiCreditUsageResponse resp = buildResponse(50, 5.0);
        when(billingClient.getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString()))
                .thenReturn(resp);

        AiCreditUsageResponse result =
                repository.fetchDayWithRetry("myorg", "alice", 2025, 6, 15);

        assertThat(result).isSameAs(resp);
        verify(billingClient, times(1))
                .getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString());
    }

    // =========================================================================
    // fetchDayWithRetry – exception routing
    // =========================================================================

    @Test
    void fetchDay_rethrows_WebApplicationException_on_429() {
        // Retryable statuses rethrow WebApplicationException so that
        // the @Retry interceptor can retry the call in production.
        WebApplicationException ex = webAppException(429);
        when(billingClient.getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString()))
                .thenThrow(ex);

        assertThatThrownBy(() -> repository.fetchDayWithRetry("org", "user", 2025, 1, 1))
                .isInstanceOf(WebApplicationException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 501, 502, 503, 505})
    void fetchDay_rethrows_WebApplicationException_on_5xx(int status) {
        WebApplicationException ex = webAppException(status);
        when(billingClient.getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString()))
                .thenThrow(ex);

        assertThatThrownBy(() -> repository.fetchDayWithRetry("org", "user", 2025, 1, 1))
                .isInstanceOf(WebApplicationException.class);
    }

    @Test
    void fetchDay_throws_GitHubApiException_on_403() {
        WebApplicationException ex = webAppException(403);
        when(billingClient.getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString()))
                .thenThrow(ex);

        assertThatThrownBy(() -> repository.fetchDayWithRetry("org", "user", 2025, 1, 1))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                .isEqualTo(403);

        verify(billingClient, times(1))
                .getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString());
    }

    @Test
    void fetchDay_throws_GitHubApiException_on_404() {
        WebApplicationException ex = webAppException(404);
        when(billingClient.getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString()))
                .thenThrow(ex);

        assertThatThrownBy(() -> repository.fetchDayWithRetry("org", "user", 2025, 1, 1))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                .isEqualTo(404);

        verify(billingClient, times(1))
                .getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString());
    }

    // =========================================================================
    // findByOrgAndUserAndMonth – month boundary and error propagation
    // =========================================================================

    @Test
    void findByOrgAndUserAndMonth_wraps_exhausted_retry_as_GitHubApiException() {
        // After @Retry exhausts retries, WebApplicationException propagates to
        // findByOrgAndUserAndMonth, which must wrap it as GitHubApiException.
        // In unit tests (no CDI), self.fetchDayWithRetry() == repository.fetchDayWithRetry(),
        // so a retryable status rethrows WebApplicationException immediately.
        WebApplicationException ex = webAppException(429);
        when(billingClient.getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString()))
                .thenThrow(ex);

        assertThatThrownBy(() -> repository.findByOrgAndUserAndMonth("org", "user", YearMonth.of(2025, 1)))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                .isEqualTo(429);
    }

    @Test
    void findByOrgAndUserAndMonth_skips_days_with_empty_usageItems() {
        AiCreditUsageResponse emptyResp = new AiCreditUsageResponse();

        // Feb 2025 has 28 days
        YearMonth feb2025 = YearMonth.of(2025, 2);
        when(billingClient.getAiCreditUsage(eq("org"), eq(2025), eq(2), anyInt(), eq("bob")))
                .thenReturn(emptyResp);

        var report = repository.findByOrgAndUserAndMonth("org", "bob", feb2025);

        assertThat(report.isEmpty()).isTrue();
        assertThat(report.getDailyUsages()).isEmpty();
        verify(billingClient, times(28))
                .getAiCreditUsage(anyString(), anyInt(), anyInt(), anyInt(), anyString());
    }

    @Test
    void findByOrgAndUserAndMonth_only_includes_days_with_data() {
        AiCreditUsageResponse emptyResp = new AiCreditUsageResponse();
        AiCreditUsageResponse dataResp = buildResponse(10, 1.0);

        YearMonth feb2025 = YearMonth.of(2025, 2);
        // Return data only for day 14
        when(billingClient.getAiCreditUsage(eq("org"), eq(2025), eq(2), anyInt(), eq("carol")))
                .thenReturn(emptyResp);
        when(billingClient.getAiCreditUsage("org", 2025, 2, 14, "carol"))
                .thenReturn(dataResp);

        var report = repository.findByOrgAndUserAndMonth("org", "carol", feb2025);

        assertThat(report.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(report.getDailyUsages()).hasSize(1);
        assertThat(report.getDailyUsages().get(0).getDate().getDayOfMonth()).isEqualTo(14);
    }

    @Test
    void findByOrgAndUserAndMonth_capturesFetchedAtBeforeApiCallsComplete() {
        YearMonth feb2025 = YearMonth.of(2025, 2);
        Instant before = Instant.now();
        AtomicReference<Instant> firstCallEnteredAt = new AtomicReference<>();
        when(billingClient.getAiCreditUsage(eq("org"), eq(2025), eq(2), anyInt(), eq("alice")))
                .thenAnswer(inv -> {
                    int day = inv.getArgument(3);
                    if (day == 1) {
                        Thread.sleep(10);
                        firstCallEnteredAt.set(Instant.now());
                    }
                    return new AiCreditUsageResponse();
                });

        var report = repository.findByOrgAndUserAndMonth("org", "alice", feb2025);

        assertThat(firstCallEnteredAt.get()).isNotNull();
        assertThat(report.getFetchedAt()).isAfterOrEqualTo(before);
        assertThat(report.getFetchedAt()).isBefore(firstCallEnteredAt.get());
    }

    @Test
    void findOrgCreditPoolUsage_capturesFetchedAtBeforeApiCallsComplete() {
        Instant before = Instant.now();
        AtomicReference<Instant> firstCallEnteredAt = new AtomicReference<>();
        when(billingClient.getAiCreditUsage("org", 2026, 9, null))
                .thenAnswer(inv -> {
                    Thread.sleep(10);
                    firstCallEnteredAt.set(Instant.now());
                    return buildResponse(12, 6.0);
                });
        when(billingClient.getBudgets("org", 100, 1, null, null))
                .thenReturn(buildBudgetsResponse(matchingBudget(10, true)));

        var result = repository.findOrgCreditPoolUsage("org", YearMonth.of(2026, 9));

        assertThat(firstCallEnteredAt.get()).isNotNull();
        assertThat(result.getFetchedAt()).isAfterOrEqualTo(before);
        assertThat(result.getFetchedAt()).isBefore(firstCallEnteredAt.get());
    }

    @Test
    void findOrgDailyUsage_calls_daily_endpoint_without_login_filter() {
        AiCreditUsageResponse emptyResp = new AiCreditUsageResponse();
        AiCreditUsageResponse dataResp = buildResponse(10, 1.0);
        YearMonth feb2025 = YearMonth.of(2025, 2);

        when(billingClient.getAiCreditUsage(eq("org"), eq(2025), eq(2), anyInt(), isNull()))
                .thenReturn(emptyResp);
        when(billingClient.getAiCreditUsage("org", 2025, 2, 14, null))
                .thenReturn(dataResp);

        var report = repository.findOrgDailyUsage("org", feb2025);

        assertThat(report.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(report.getDailyUsages()).hasSize(1);
        assertThat(report.getDailyUsages().get(0).getDate().getDayOfMonth()).isEqualTo(14);
        assertThat(report.getLogin()).isEmpty();
        verify(billingClient, times(28))
                .getAiCreditUsage(eq("org"), eq(2025), eq(2), anyInt(), isNull());
    }

    @Test
    void findOrgDailyUsage_currentMonthSkipsFutureUtcDays() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), isNull()))
                .thenReturn(new AiCreditUsageResponse());

        var report = repository.findOrgDailyUsage("org", YearMonth.of(2026, 12));

        assertThat(report.getCoverageEndDate()).isEqualTo(LocalDate.of(2026, 12, 15));
        verify(billingClient, times(15))
                .getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), isNull());
        verify(billingClient, never())
                .getAiCreditUsage("org", 2026, 12, 16, null);
        verify(billingClient, never()).getBudgets(anyString(), anyInt(), anyInt(), any(), any());
    }

    @Test
    void findOrgDailyUsage_preservesFetchWindowCutoffAndStartFetchedAtWhenUtcDateRollsOverMidFetch() {
        Instant startedAt = Instant.parse("2026-12-03T23:59:59Z");
        AtomicReference<Instant> nowRef = new AtomicReference<>(startedAt);
        repository.clock = mutableUtcClock(nowRef);
        repository.maxConcurrencyConfig = Optional.of("1");
        repository.initConcurrency();

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), isNull()))
                .thenAnswer(inv -> {
                    int day = inv.getArgument(3);
                    if (day == 2) {
                        nowRef.set(Instant.parse("2026-12-04T00:00:00Z"));
                    }
                    return buildResponse(10, 1.0);
                });

        var report = repository.findOrgDailyUsage("org", YearMonth.of(2026, 12));

        assertThat(report.getDailyUsages()).hasSize(3);
        assertThat(report.getCoverageEndDate()).isEqualTo(LocalDate.of(2026, 12, 3));
        assertThat(report.getFetchedAt()).isEqualTo(startedAt);
        assertThat(report.getDataSource()).isEqualTo(UsageDataSource.API);
    }

    @Test
    void findOrgDailyUsage_runsInParallelAndRespectsMaxConcurrency() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-10T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("3");
        repository.initConcurrency();

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        CountDownLatch waveFull = new CountDownLatch(3);

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), isNull()))
                .thenAnswer(inv -> {
                    int current = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(current, Math::max);
                    try {
                        waveFull.countDown();
                        if (!waveFull.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Expected 3 concurrent requests");
                        }
                        return new AiCreditUsageResponse();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });

        repository.findOrgDailyUsage("org", YearMonth.of(2026, 12));

        assertThat(maxInFlight.get()).isEqualTo(3);
    }

    @Test
    void findOrgDailyUsage_sortsDailyUsagesAscendingRegardlessOfCompletionOrder() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("6");
        repository.initConcurrency();

        CountDownLatch day3Done = new CountDownLatch(1);
        CountDownLatch day2Done = new CountDownLatch(1);

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), isNull()))
                .thenAnswer(inv -> {
                    int day = inv.getArgument(3);
                    if (day == 2 && !day3Done.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for day 3");
                    }
                    if (day == 1 && !day2Done.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for day 2");
                    }
                    AiCreditUsageResponse resp = buildResponse(day * 10.0, day * 1.0);
                    if (day == 3) {
                        day3Done.countDown();
                    } else if (day == 2) {
                        day2Done.countDown();
                    }
                    return resp;
                });

        var report = repository.findOrgDailyUsage("org", YearMonth.of(2026, 12));

        assertThat(report.getDailyUsages())
                .extracting(d -> d.getDate().getDayOfMonth())
                .containsExactly(1, 2, 3);
    }

    @Test
    void findOrgDailyUsage_cancelsRemainingTasksOnError() throws InterruptedException {
        repository.clock = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("6");
        repository.initConcurrency();

        WebApplicationException forbidden = webAppException(403);
        CountDownLatch siblingStarted = new CountDownLatch(1);
        CountDownLatch siblingCancelled = new CountDownLatch(1);

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), isNull()))
                .thenAnswer(inv -> {
                    int day = inv.getArgument(3);
                    if (day == 1) {
                        if (!siblingStarted.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting for sibling task to start");
                        }
                        throw forbidden;
                    }
                    if (day == 2) {
                        siblingStarted.countDown();
                    }
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        if (day == 2) {
                            siblingCancelled.countDown();
                        }
                        Thread.currentThread().interrupt();
                    }
                    return new AiCreditUsageResponse();
                });

        assertThatThrownBy(() -> repository.findOrgDailyUsage("org", YearMonth.of(2026, 12)))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                .isEqualTo(403);
        assertThat(siblingCancelled.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void findOrgDailyUsage_wrapsProcessingExceptionAsGitHubApiException() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
        ProcessingException failure = new ProcessingException("connection reset");
        lenient().when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), isNull()))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getAiCreditUsage("org", 2026, 12, 1, null))
                .thenThrow(failure);

        assertThatThrownBy(() -> repository.findOrgDailyUsage("org", YearMonth.of(2026, 12)))
                .isInstanceOf(GitHubApiException.class)
                .satisfies(ex -> {
                    GitHubApiException apiEx = (GitHubApiException) ex;
                    assertThat(apiEx.getHttpStatus()).isEqualTo(500);
                    assertThat(apiEx.getSummary()).isEqualTo("GitHub API request failed.");
                    assertThat(apiEx.getCause()).isSameAs(failure);
                });
    }

    @Test
    void findOrgDailyUsage_wrapsExhaustedRetryAsGitHubApiException() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
        WebApplicationException rateLimited = webAppException(429);
        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), isNull()))
                .thenThrow(rateLimited);

        assertThatThrownBy(() -> repository.findOrgDailyUsage("org", YearMonth.of(2026, 12)))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                .isEqualTo(429);
    }

    @Test
    void formatTarget_omitsLoginWhenNullOrBlank() {
        assertThat(GitHubApiUsageRepository.formatTarget("my-org", null)).isEqualTo("my-org");
        assertThat(GitHubApiUsageRepository.formatTarget("my-org", "")).isEqualTo("my-org");
        assertThat(GitHubApiUsageRepository.formatTarget("my-org", "   ")).isEqualTo("my-org");
        assertThat(GitHubApiUsageRepository.formatTarget("my-org", "alice")).isEqualTo("my-org/alice");
    }

    @Test
    void findOrgCreditPoolUsage_maps_matching_organization_ai_credit_budget() {
        when(billingClient.getAiCreditUsage("org", 2026, 9, null))
                .thenReturn(buildResponse(12, 6.0));
        when(billingClient.getBudgets("org", 100, 1, null, null))
                .thenReturn(buildBudgetsResponse(matchingBudget(10, true), repositoryBudget()));

        var result = repository.findOrgCreditPoolUsage("org", YearMonth.of(2026, 9));

        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getTotalPoolCapacity()).isNull();
        assertThat(result.getRemainingPool()).isNull();
        assertThat(result.getUsageRatePercent()).isNull();
        assertThat(result.getTotalNetQuantity()).isEqualByComparingTo("12.0");
        assertThat(result.getAdditionalBudgetCredits()).isEqualByComparingTo("1000.0");
        assertThat(result.getAdditionalCreditsUsedWithinBudget()).isEqualByComparingTo("12.0");
        assertThat(result.getRemainingAdditionalCredits()).isEqualByComparingTo("988.0");
        assertThat(result.isPreventFurtherUsage()).isTrue();
    }

    @Test
    void findOrgCreditPoolUsage_maps_organization_ai_credit_budget_before_usage_starts() {
        when(billingClient.getAiCreditUsage("org", 2026, 9, null))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets("org", 100, 1, null, null))
                .thenReturn(buildBudgetsResponse(matchingBudget(10, true)));

        var result = repository.findOrgCreditPoolUsage("org", YearMonth.of(2026, 9));

        assertThat(result.getTotalNetQuantity()).isEqualByComparingTo("0");
        assertThat(result.isAdditionalBudgetSet()).isTrue();
        assertThat(result.getAdditionalBudgetCredits()).isEqualByComparingTo("1000");
        assertThat(result.isPreventFurtherUsage()).isTrue();
        verify(billingClient).getBudgets("org", 100, 1, null, null);
    }

    @Test
    void findOrgCreditPoolUsage_leaves_budget_unset_when_no_matching_org_ai_credit_budget_exists() {
        when(billingClient.getAiCreditUsage("org", 2026, 9, null))
                .thenReturn(buildResponse(12, 6.0));
        when(billingClient.getBudgets("org", 100, 1, null, null))
                .thenReturn(buildBudgetsResponse(repositoryBudget()));

        var result = repository.findOrgCreditPoolUsage("org", YearMonth.of(2026, 9));

        assertThat(result.isAdditionalBudgetSet()).isFalse();
        assertThat(result.getAdditionalBudgetCredits()).isNull();
        assertThat(result.isCreditBudgetOverageVisible()).isFalse();
    }

    @Test
    void findOrgCreditPoolUsage_follows_budget_pagination_until_match_is_found() {
        when(billingClient.getAiCreditUsage("org", 2026, 9, null))
                .thenReturn(buildResponse(12, 6.0));
        when(billingClient.getBudgets("org", 100, 1, null, null))
                .thenReturn(buildBudgetsResponse(true, repositoryBudget()));
        when(billingClient.getBudgets("org", 100, 2, null, null))
                .thenReturn(buildBudgetsResponse(false, matchingBudget(15, false)));

        var result = repository.findOrgCreditPoolUsage("org", YearMonth.of(2026, 9));

        assertThat(result.getAdditionalBudgetCredits()).isEqualByComparingTo("1500.0");
        assertThat(result.isPreventFurtherUsage()).isFalse();
        verify(billingClient).getBudgets("org", 100, 1, null, null);
        verify(billingClient).getBudgets("org", 100, 2, null, null);
    }

    @Test
    void findByOrgAndUserAndMonth_maps_matching_current_user_ai_credit_budget() {
        YearMonth currentMonth = YearMonth.now(java.time.ZoneOffset.UTC);
        AiCreditUsageResponse emptyResponse = new AiCreditUsageResponse();
        UsageItemDto usage = new UsageItemDto();
        usage.setProduct("Copilot");
        usage.setSku("AI Credits");
        usage.setModel("gpt-4o");
        usage.setUnitType("credits");
        usage.setGrossQuantity(12);
        usage.setDiscountQuantity(12);
        usage.setNetQuantity(0);
        usage.setNetAmount(1.0);
        AiCreditUsageResponse usageResponse = new AiCreditUsageResponse();
        usageResponse.setUsageItems(List.of(usage));
        when(billingClient.getAiCreditUsage(eq("org"), eq(currentMonth.getYear()),
                eq(currentMonth.getMonthValue()), anyInt(), eq("alice")))
                .thenReturn(emptyResponse);
        when(billingClient.getAiCreditUsage("org", currentMonth.getYear(),
                currentMonth.getMonthValue(), 1, "alice"))
                .thenReturn(usageResponse);
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponseWithEffectiveBudget(
                        effectiveBudget("user-alice", 10, 0.7),
                        userBudget("alice", 10),
                        userBudget("bob", 20),
                        matchingBudget(30, true)));

        var result = repository.findByOrgAndUserAndMonth("org", "alice", currentMonth);

        assertThat(result.getUserBudgetCapacityCredits()).isEqualByComparingTo("1000");
        assertThat(result.getUserBudgetConsumedCredits()).isEqualByComparingTo("70");
        assertThat(result.getRemainingUserBudgetCredits()).isEqualByComparingTo("930");
        assertThat(result.getUserBudgetUsageRatePercent()).isEqualByComparingTo("7");
        assertThat(result.isUniversalBudget()).isFalse();
        assertThat(result.isPreventFurtherUserBudgetUsage()).isTrue();
        verify(billingClient).getBudgets("org", 100, 1, "user", "alice");
        verify(billingClient, never())
                .getBudgets("org", 100, 1, "multi_user_customer", "alice");
    }

    @Test
    void findByOrgAndUserAndMonth_preserves_usage_when_budget_lookup_fails() {
        YearMonth currentMonth = YearMonth.now(java.time.ZoneOffset.UTC);
        WebApplicationException budgetFailure = webAppException(403);
        when(billingClient.getAiCreditUsage(eq("org"), eq(currentMonth.getYear()),
                eq(currentMonth.getMonthValue()), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getAiCreditUsage("org", currentMonth.getYear(),
                currentMonth.getMonthValue(), 1, "alice"))
                .thenReturn(buildResponse(12, 1));
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenThrow(budgetFailure);

        var result = repository.findByOrgAndUserAndMonth("org", "alice", currentMonth);

        assertThat(result.getDailyUsages()).hasSize(1);
        assertThat(result.getTotalGrossQuantity()).isEqualTo(12);
        assertThat(result.isUserBudgetLookupUnavailable()).isTrue();
        assertThat(result.isUserBudgetSet()).isFalse();
        verify(billingClient, never())
                .getBudgets("org", 100, 1, "multi_user_customer", "alice");
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "multi_user_customer"})
    void findByOrgAndUserAndMonth_preserves_usage_when_budget_processing_fails(String failedScope) {
        YearMonth currentMonth = YearMonth.now(java.time.ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(currentMonth.getYear()),
                eq(currentMonth.getMonthValue()), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getAiCreditUsage("org", currentMonth.getYear(),
                currentMonth.getMonthValue(), 1, "alice"))
                .thenReturn(buildResponse(12, 1));
        if ("multi_user_customer".equals(failedScope)) {
            when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                    .thenReturn(buildBudgetsResponse());
        }
        when(billingClient.getBudgets("org", 100, 1, failedScope, "alice"))
                .thenThrow(new ProcessingException("Budget request failed"));

        var result = repository.findByOrgAndUserAndMonth("org", "alice", currentMonth);

        assertThat(result.getDailyUsages()).hasSize(1);
        assertThat(result.getTotalGrossQuantity()).isEqualTo(12);
        assertThat(result.isUserBudgetLookupUnavailable()).isTrue();
        assertThat(result.isUserBudgetSet()).isFalse();
    }

    @Test
    void findByOrgAndUserAndMonth_uses_universal_budget_when_user_budget_is_unset() {
        YearMonth currentMonth = YearMonth.now(java.time.ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(currentMonth.getYear()),
                eq(currentMonth.getMonthValue()), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getAiCreditUsage("org", currentMonth.getYear(),
                currentMonth.getMonthValue(), 1, "alice"))
                .thenReturn(buildResponse(12, 1));
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponseWithEffectiveBudget(
                        effectiveBudget("universal-1", 25, 4.5),
                        universalBudget("universal-1", 25, 9)));

        var result = repository.findByOrgAndUserAndMonth("org", "alice", currentMonth);

        assertThat(result.isUserBudgetSet()).isTrue();
        assertThat(result.isUniversalBudget()).isTrue();
        assertThat(result.getUserBudgetCapacityCredits()).isEqualByComparingTo("2500");
        assertThat(result.getUserBudgetConsumedCredits()).isEqualByComparingTo("450");
        assertThat(result.getRemainingUserBudgetCredits()).isEqualByComparingTo("2050");
        assertThat(result.getUserBudgetUsageRatePercent()).isEqualByComparingTo("18");
        verify(billingClient).getBudgets("org", 100, 1, "multi_user_customer", "alice");
    }

    @Test
    void findByOrgAndUserAndMonth_leaves_budget_unset_when_no_user_or_universal_budget_exists() {
        YearMonth currentMonth = YearMonth.now(java.time.ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(currentMonth.getYear()),
                eq(currentMonth.getMonthValue()), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        var result = repository.findByOrgAndUserAndMonth("org", "alice", currentMonth);

        assertThat(result.isUserBudgetSet()).isFalse();
        assertThat(result.getRemainingUserBudgetCredits()).isNull();
        assertThat(result.getUserBudgetUsageRatePercent()).isNull();
    }

    @Test
    void findByOrgAndUserAndMonth_does_not_fetch_user_budget_for_past_month() {
        YearMonth pastMonth = YearMonth.now(java.time.ZoneOffset.UTC).minusMonths(1);
        when(billingClient.getAiCreditUsage(eq("org"), eq(pastMonth.getYear()),
                eq(pastMonth.getMonthValue()), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());

        var result = repository.findByOrgAndUserAndMonth("org", "alice", pastMonth);

        assertThat(result.isUserBudgetSet()).isFalse();
        verify(billingClient, never()).getBudgets(anyString(), anyInt(), anyInt(), anyString(), any());
    }

    // =========================================================================
    // findCopilotBillingInfo
    // =========================================================================

    @Test
    void findCopilotBillingInfo_returns_empty_on_404() {
        WebApplicationException ex = webAppException(404);
        when(billingClient.getCopilotBilling("org"))
                .thenThrow(ex);

        var result = repository.findCopilotBillingInfo("org");

        assertThat(result).isEmpty();
    }

    @Test
    void findCopilotBillingInfo_returns_empty_on_null_response() {
        when(billingClient.getCopilotBilling("org")).thenReturn(null);

        assertThat(repository.findCopilotBillingInfo("org")).isEmpty();
    }

    @Test
    void findCopilotBillingInfo_maps_response_to_domain() {
        SeatBreakdownDto seatBreakdown = new SeatBreakdownDto();
        seatBreakdown.setTotal(42);
        CopilotBillingResponse response = new CopilotBillingResponse();
        response.setSeatBreakdown(seatBreakdown);
        response.setPlanType("business");
        when(billingClient.getCopilotBilling("org")).thenReturn(response);

        var result = repository.findCopilotBillingInfo("org");

        assertThat(result).isPresent();
        assertThat(result.get().getTotalSeats()).isEqualTo(42);
        assertThat(result.get().getPlanType()).isEqualTo("business");
    }

    @Test
    void findCopilotBillingInfo_throws_on_non_404_client_error() {
        WebApplicationException ex = webAppException(403);
        when(billingClient.getCopilotBilling("org"))
                .thenThrow(ex);

        assertThatThrownBy(() -> repository.findCopilotBillingInfo("org"))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                .isEqualTo(403);
    }

    @Test
    void findCopilotBillingInfo_doesNotBlockWhenPerUserPermitsAreExhausted() throws InterruptedException {
        repository.maxConcurrencyConfig = Optional.of("1");
        repository.initConcurrency();
        repository.requestSemaphore().acquire();
        try {
            SeatBreakdownDto seatBreakdown = new SeatBreakdownDto();
            seatBreakdown.setTotal(7);
            CopilotBillingResponse response = new CopilotBillingResponse();
            response.setSeatBreakdown(seatBreakdown);
            response.setPlanType("business");
            when(billingClient.getCopilotBilling("org")).thenReturn(response);

            var result = assertTimeoutPreemptively(
                    Duration.ofSeconds(2),
                    () -> repository.findCopilotBillingInfo("org"));

            assertThat(result).isPresent();
            assertThat(result.get().getTotalSeats()).isEqualTo(7);
            assertThat(repository.requestSemaphore().availablePermits()).isZero();
        } finally {
            repository.requestSemaphore().release();
        }
    }

    @Test
    void perUserRetryMethods_releasePermitOnRetryableException() {
        repository.maxConcurrencyConfig = Optional.of("1");
        repository.initConcurrency();

        WebApplicationException rateLimited = webAppException(429);
        WebApplicationException serverError = webAppException(503);
        when(billingClient.getAiCreditUsage("org", 2026, 12, 1, "alice")).thenThrow(rateLimited);
        when(billingClient.getCopilotSeat("org", "alice")).thenThrow(serverError);
        when(billingClient.getCopilotBilling("org")).thenThrow(rateLimited);
        when(billingClient.getBudgets("org", 100, 1, "user", "alice")).thenThrow(serverError);

        assertThatThrownBy(() -> repository.fetchDayWithRetry("org", "alice", 2026, 12, 1))
                .isSameAs(rateLimited);
        assertThat(repository.requestSemaphore().availablePermits()).isEqualTo(1);

        assertThatThrownBy(() -> repository.fetchCopilotSeatWithRetry("org", "alice"))
                .isSameAs(serverError);
        assertThat(repository.requestSemaphore().availablePermits()).isEqualTo(1);

        assertThatThrownBy(() -> repository.fetchCopilotBillingForPerUserWithRetry("org"))
                .isSameAs(rateLimited);
        assertThat(repository.requestSemaphore().availablePermits()).isEqualTo(1);

        assertThatThrownBy(() -> repository.fetchPerUserBudgetsWithRetry("org", 1, "user", "alice"))
                .isSameAs(serverError);
        assertThat(repository.requestSemaphore().availablePermits()).isEqualTo(1);
    }

    @Test
    void findCopilotBillingInfoForPerUser_waitsForPerUserPermitAndReleasesIt() throws InterruptedException {
        repository.maxConcurrencyConfig = Optional.of("1");
        repository.initConcurrency();
        repository.requestSemaphore().acquire();

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        SeatBreakdownDto seatBreakdown = new SeatBreakdownDto();
        seatBreakdown.setTotal(3);
        CopilotBillingResponse response = new CopilotBillingResponse();
        response.setSeatBreakdown(seatBreakdown);
        response.setPlanType("business");
        when(billingClient.getCopilotBilling("org")).thenAnswer(inv -> {
            entered.countDown();
            return response;
        });

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AtomicReference<Optional<io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo>> resultRef =
                    new AtomicReference<>();
            executor.submit(() -> {
                resultRef.set(repository.findCopilotBillingInfoForPerUser("org"));
                completed.countDown();
            });

            // While the sole per-user permit is held, the per-user billing lookup must wait.
            assertThat(entered.await(200, TimeUnit.MILLISECONDS)).isFalse();
            repository.requestSemaphore().release();

            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(resultRef.get()).isPresent();
            assertThat(resultRef.get().get().getTotalSeats()).isEqualTo(3);
            assertThat(repository.requestSemaphore().availablePermits()).isEqualTo(1);
        }
    }

    @Test
    void findCopilotBillingInfoForPerUser_returnsEmptyOn404AndPropagatesNon404Errors() {
        WebApplicationException notFound = webAppException(404);
        when(billingClient.getCopilotBilling("org-missing")).thenThrow(notFound);
        assertThat(repository.findCopilotBillingInfoForPerUser("org-missing")).isEmpty();

        WebApplicationException forbidden = webAppException(403);
        when(billingClient.getCopilotBilling("org-forbidden")).thenThrow(forbidden);
        assertThatThrownBy(() -> repository.findCopilotBillingInfoForPerUser("org-forbidden"))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                .isEqualTo(403);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    @Test
    void findCopilotSeatAssignmentDates_readsEveryPageAndNormalizesToUtc() {
        CopilotSeatsResponse firstPage = new CopilotSeatsResponse();
        firstPage.setSeats(Collections.nCopies(100, seat("2026-10-01T00:00:00Z")));
        CopilotSeatsResponse secondPage = new CopilotSeatsResponse();
        secondPage.setSeats(List.of(seat("2026-11-02T00:30:00+09:00")));
        when(billingClient.getCopilotSeats("org", 100, 1)).thenReturn(firstPage);
        when(billingClient.getCopilotSeats("org", 100, 2)).thenReturn(secondPage);

        var dates = repository.findCopilotSeatAssignmentDates("org");

        assertThat(dates).hasSize(101);
        assertThat(dates.get(100)).isEqualTo(LocalDate.of(2026, 11, 1));
        verify(billingClient, never()).getCopilotSeats("org", 100, 3);
    }

    @Test
    void findCopilotSeatAssignmentDate_mapsQueriedUserSeat() {
        when(billingClient.getCopilotSeat("org", "alice"))
                .thenReturn(seat("2026-11-02T09:33:14+09:00"));

        assertThat(repository.findCopilotSeatAssignmentDate("org", "alice"))
                .contains(LocalDate.of(2026, 11, 2));
    }

    @Test
    void findCopilotSeatAssignmentDate_returnsEmptyForMissingSeat() {
        WebApplicationException ex = webAppException(404);
        when(billingClient.getCopilotSeat("org", "alice")).thenThrow(ex);

        assertThat(repository.findCopilotSeatAssignmentDate("org", "alice")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 429, 503})
    void seatLookups_surfaceFailuresRatherThanFullSeatFallback(int status) {
        WebApplicationException ex = webAppException(status);
        when(billingClient.getCopilotSeats("org", 100, 1)).thenThrow(ex);
        when(billingClient.getCopilotSeat("org", "alice")).thenThrow(ex);

        assertThatThrownBy(() -> repository.findCopilotSeatAssignmentDates("org"))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(status);
        assertThatThrownBy(() -> repository.findCopilotSeatAssignmentDate("org", "alice"))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(status);
    }

    @Test
    void findCopilotSeatAssignmentDates_returnsEmptyForNoSeats() {
        when(billingClient.getCopilotSeats("org", 100, 1)).thenReturn(new CopilotSeatsResponse());

        assertThat(repository.findCopilotSeatAssignmentDates("org")).isEmpty();
    }

    @Test
    void findCopilotSeatAssignmentDate_rejectsMissingAssignmentDate() {
        when(billingClient.getCopilotSeat("org", "alice")).thenReturn(new CopilotSeatDto());

        assertThatThrownBy(() -> repository.findCopilotSeatAssignmentDate("org", "alice"))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(502);
    }

    @Test
    void findCopilotSeatAssignmentDate_rejectsInvalidAssignmentDate() {
        when(billingClient.getCopilotSeat("org", "alice")).thenReturn(seat("not-a-date"));

        assertThatThrownBy(() -> repository.findCopilotSeatAssignmentDate("org", "alice"))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(502);
    }

    // =========================================================================
    // Future-day skipping (UTC clock control)
    // =========================================================================

    @Test
    void findByOrgAndUserAndMonth_currentMonthFirstDay_requestsOnlyDayOne() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage("org", 2026, 12, 1, "alice"))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

        verify(billingClient, times(1))
                .getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice"));
        verify(billingClient).getAiCreditUsage("org", 2026, 12, 1, "alice");
    }

    @Test
    void findByOrgAndUserAndMonth_currentMonthMidMonth_skipsFutureDays() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

        verify(billingClient, times(15))
                .getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice"));
        verify(billingClient, never())
                .getAiCreditUsage("org", 2026, 12, 16, "alice");
    }

    @Test
    void findByOrgAndUserAndMonth_currentMonthLastDay_requestsAllDays() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-31T23:59:59Z"), ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

        verify(billingClient, times(31))
                .getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice"));
    }

    @Test
    void findByOrgAndUserAndMonth_leapYearFebruary_respectsTodayAndPastMonthEnd() {
        repository.clock = Clock.fixed(Instant.parse("2024-02-15T06:00:00Z"), ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(2024), eq(2), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2024, 2));
        verify(billingClient, times(15))
                .getAiCreditUsage(eq("org"), eq(2024), eq(2), anyInt(), eq("alice"));

        reset(billingClient);
        repository.clock = Clock.fixed(Instant.parse("2024-02-29T18:00:00Z"), ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(2024), eq(2), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2024, 2));
        verify(billingClient, times(29))
                .getAiCreditUsage(eq("org"), eq(2024), eq(2), anyInt(), eq("alice"));

        reset(billingClient);
        repository.clock = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC);
        when(billingClient.getAiCreditUsage(eq("org"), eq(2024), eq(2), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());

        repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2024, 2));
        verify(billingClient, times(29))
                .getAiCreditUsage(eq("org"), eq(2024), eq(2), anyInt(), eq("alice"));
        verify(billingClient, never()).getBudgets(anyString(), anyInt(), anyInt(), any(), any());
    }

    @Test
    void findByOrgAndUserAndMonth_usesUtcDateEvenWhenClockZoneIsNotUtc() {
        // 2026-12-25T20:00:00Z is 2026-12-26T05:00:00+09:00 in Asia/Tokyo
        repository.clock = Clock.fixed(Instant.parse("2026-12-25T20:00:00Z"), ZoneId.of("Asia/Tokyo"));
        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

        verify(billingClient, times(25))
                .getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice"));
        verify(billingClient, never())
                .getAiCreditUsage("org", 2026, 12, 26, "alice");
    }

    // =========================================================================
    // Parallel execution, ordering, concurrency cap, fail-fast, fallback
    // =========================================================================

    @Test
    void findByOrgAndUserAndMonth_runsInParallelAndRespectsMaxConcurrency() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-10T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("3");
        repository.initConcurrency();

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        CountDownLatch waveFull = new CountDownLatch(3);

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenAnswer(inv -> {
                    int current = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(current, Math::max);
                    try {
                        waveFull.countDown();
                        if (!waveFull.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Expected 3 concurrent requests");
                        }
                        return new AiCreditUsageResponse();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenAnswer(inv -> {
                    int current = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(current, Math::max);
                    try {
                        waveFull.countDown();
                        if (!waveFull.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Expected 3 concurrent requests");
                        }
                        return buildBudgetsResponse();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

        assertThat(maxInFlight.get()).isEqualTo(3);
    }

    @Test
    void findByOrgAndUserAndMonth_sortsDailyUsagesAscendingRegardlessOfCompletionOrder() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("6");
        repository.initConcurrency();

        CountDownLatch day3Done = new CountDownLatch(1);
        CountDownLatch day2Done = new CountDownLatch(1);

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenAnswer(inv -> {
                    int day = inv.getArgument(3);
                    if (day == 2 && !day3Done.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for day 3");
                    }
                    if (day == 1 && !day2Done.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for day 2");
                    }
                    AiCreditUsageResponse resp = buildResponse(day * 10.0, day * 1.0);
                    if (day == 3) {
                        day3Done.countDown();
                    } else if (day == 2) {
                        day2Done.countDown();
                    }
                    return resp;
                });
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        var report = repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

        assertThat(report.getDailyUsages())
                .extracting(d -> d.getDate().getDayOfMonth())
                .containsExactly(1, 2, 3);
    }

    @Test
    void findByOrgAndUserAndMonth_cancelsRemainingTasksOnMandatoryError() throws InterruptedException {
        repository.clock = Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("6");
        repository.initConcurrency();

        WebApplicationException forbidden = webAppException(403);
        CountDownLatch interruptibleStarted = new CountDownLatch(1);
        CountDownLatch ignoringStarted = new CountDownLatch(1);
        CountDownLatch interruptibleCancelled = new CountDownLatch(1);
        CountDownLatch releaseIgnoredSibling = new CountDownLatch(1);

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenAnswer(inv -> {
                    int day = inv.getArgument(3);
                    if (day == 1) {
                        if (!interruptibleStarted.await(5, TimeUnit.SECONDS)
                                || !ignoringStarted.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting for sibling tasks to start");
                        }
                        throw forbidden;
                    }
                    if (day == 2) {
                        interruptibleStarted.countDown();
                        try {
                            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                            interruptibleCancelled.countDown();
                            Thread.currentThread().interrupt();
                        }
                        return new AiCreditUsageResponse();
                    }
                    if (day == 3) {
                        ignoringStarted.countDown();
                        // Deliberately ignore interrupts until the test releases this task in finally.
                        long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (releaseIgnoredSibling.getCount() > 0) {
                            long remainingNs = deadlineNs - System.nanoTime();
                            if (remainingNs <= 0) {
                                break;
                            }
                            try {
                                releaseIgnoredSibling.await(remainingNs, TimeUnit.NANOSECONDS);
                            } catch (InterruptedException ignored) {
                                // Intentionally ignore to verify fail-fast does not block on shutdown.
                            }
                        }
                        return new AiCreditUsageResponse();
                    }
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return new AiCreditUsageResponse();
                });
        lenient().when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenAnswer(inv -> {
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return buildBudgetsResponse();
                });

        try {
            long startNs = System.nanoTime();
            assertThatThrownBy(() -> repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12)))
                    .isInstanceOf(GitHubApiException.class)
                    .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                    .isEqualTo(403);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

            assertThat(elapsedMs).isLessThan(2_000L);
            assertThat(interruptibleCancelled.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseIgnoredSibling.countDown();
        }
    }

    @Test
    void findByOrgAndUserAndMonth_outerThreadInterruptCancelsDayBudgetAndPermitWaitingTasks()
            throws InterruptedException {
        repository.clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("2");
        repository.initConcurrency();

        CountDownLatch twoActive = new CountDownLatch(2);
        CountDownLatch twoInterrupted = new CountDownLatch(2);
        AtomicReference<Throwable> outerError = new AtomicReference<>();
        AtomicBoolean outerInterruptedFlag = new AtomicBoolean(false);

        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        repository.executorServiceOverride = executor;
        try {
            when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                    .thenAnswer(inv -> {
                        twoActive.countDown();
                        try {
                            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                            twoInterrupted.countDown();
                            Thread.currentThread().interrupt();
                        }
                        return new AiCreditUsageResponse();
                    });
            lenient().when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                    .thenAnswer(inv -> {
                        twoActive.countDown();
                        try {
                            new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                            twoInterrupted.countDown();
                            Thread.currentThread().interrupt();
                        }
                        return buildBudgetsResponse();
                    });

            Thread outer = new Thread(() -> {
                try {
                    repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));
                } catch (Throwable t) {
                    outerError.set(t);
                    outerInterruptedFlag.set(Thread.currentThread().isInterrupted());
                }
            });
            outer.start();

            assertThat(twoActive.await(5, TimeUnit.SECONDS)).isTrue();
            outer.interrupt();
            outer.join(5_000L);

            assertThat(outer.isAlive()).isFalse();
            assertThat(outerError.get()).isInstanceOf(CancellationException.class);
            assertThat(outerInterruptedFlag.get()).isTrue();
            assertThat(twoInterrupted.await(5, TimeUnit.SECONDS)).isTrue();

            // Calling shutdown() (not shutdownNow()) proves cancelAll cancelled permit-waiting tasks too.
            executor.shutdown();
            assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            repository.executorServiceOverride = null;
            executor.shutdownNow();
        }
    }

    @Test
    void findByOrgAndUserAndMonth_dropsBudgetWhenUtcMonthChangesDuringLookup() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        repository.clock = mutableUtcClock(nowRef);
        repository.maxConcurrencyConfig = Optional.of("6");
        repository.initConcurrency();

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenReturn(buildResponse(10, 1));
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenAnswer(inv -> {
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return buildBudgetsResponse(userBudget("alice", 10));
                });

        var report = repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

        assertThat(report.getDailyUsages()).hasSize(31);
        assertThat(report.isUserBudgetSet()).isFalse();
        assertThat(report.isUserBudgetLookupUnavailable()).isFalse();
    }

    @Test
    void findByOrgAndUserAndMonth_skipsBudgetWhenUtcMonthChangesBeforeLookup() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        repository.clock = mutableUtcClock(nowRef);
        repository.maxConcurrencyConfig = Optional.of("1");
        repository.initConcurrency();

        // Single-threaded FIFO executor guarantees day 1 flips the clock before budget starts.
        ExecutorService singleThread = Executors.newSingleThreadExecutor();
        repository.executorServiceOverride = singleThread;
        try {
            when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                    .thenAnswer(inv -> {
                        nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                        return buildResponse(10, 1);
                    });

            var report = repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

            assertThat(report.getDailyUsages()).hasSize(31);
            assertThat(report.isUserBudgetSet()).isFalse();
            assertThat(report.isUserBudgetLookupUnavailable()).isFalse();
            verify(billingClient, never()).getBudgets(anyString(), anyInt(), anyInt(), any(), any());
        } finally {
            repository.executorServiceOverride = null;
            singleThread.shutdownNow();
        }
    }

    @Test
    void findByOrgAndUserAndMonth_wrapsProcessingExceptionAsGitHubApiException() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("6");
        repository.initConcurrency();

        ProcessingException failure = new ProcessingException("connection reset");
        lenient().when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getAiCreditUsage("org", 2026, 12, 1, "alice"))
                .thenThrow(failure);
        lenient().when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenReturn(buildBudgetsResponse());
        lenient().when(billingClient.getBudgets("org", 100, 1, "multi_user_customer", "alice"))
                .thenReturn(buildBudgetsResponse());

        assertThatThrownBy(() -> repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12)))
                .isInstanceOf(GitHubApiException.class)
                .satisfies(ex -> {
                    GitHubApiException apiEx = (GitHubApiException) ex;
                    assertThat(apiEx.getHttpStatus()).isEqualTo(500);
                    assertThat(apiEx.getSummary()).isEqualTo("GitHub API request failed.");
                    assertThat(apiEx.getCause()).isSameAs(failure);
                });
    }

    @Test
    void findByOrgAndUserAndMonth_runsBudgetInParallelAndDoesNotCancelUsageOnFailure() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("6");
        repository.initConcurrency();

        WebApplicationException budgetFailure = webAppException(500);
        CountDownLatch bothEntered = new CountDownLatch(2);

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenAnswer(inv -> {
                    int day = inv.getArgument(3);
                    if (day == 1) {
                        bothEntered.countDown();
                        if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Day 1 and budget did not run in parallel");
                        }
                    }
                    return buildResponse(10, 1);
                });
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenAnswer(inv -> {
                    bothEntered.countDown();
                    if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Budget and day 1 did not run in parallel");
                    }
                    throw budgetFailure;
                });

        var report = repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

        assertThat(report.getDailyUsages()).hasSize(3);
        assertThat(report.isUserBudgetLookupUnavailable()).isTrue();
        assertThat(report.isUserBudgetSet()).isFalse();
    }

    @Test
    void findByOrgAndUserAndMonth_maxConcurrencyOneDoesNotDeadlockWithMultiPageBudget() {
        repository.clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
        repository.maxConcurrencyConfig = Optional.of("1");
        repository.initConcurrency();

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();

        when(billingClient.getAiCreditUsage(eq("org"), eq(2026), eq(12), anyInt(), eq("alice")))
                .thenAnswer(inv -> {
                    maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try {
                        return buildResponse(5, 0.5);
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });
        when(billingClient.getBudgets("org", 100, 1, "user", "alice"))
                .thenAnswer(inv -> {
                    maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try {
                        return buildBudgetsResponse(true, repositoryBudget());
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });
        when(billingClient.getBudgets("org", 100, 2, "user", "alice"))
                .thenAnswer(inv -> {
                    maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try {
                        return buildBudgetsResponse(false, userBudget("alice", 10));
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            repository.executorServiceOverride = executor;
            var report = repository.findByOrgAndUserAndMonth("org", "alice", YearMonth.of(2026, 12));

            assertThat(report.getDailyUsages()).hasSize(3);
            assertThat(report.getUserBudgetCapacityCredits()).isEqualByComparingTo("1000");
            assertThat(maxInFlight.get()).isEqualTo(1);
        } finally {
            repository.executorServiceOverride = null;
        }
    }

    @Test
    void unwrapCause_unwrapsNestedExecutionAndCompletionExceptions() {
        GitHubApiException root = new GitHubApiException(502, "Bad gateway");
        Throwable wrapped = new ExecutionException(new CompletionException(root));

        assertThat(GitHubApiUsageRepository.unwrapCause(wrapped)).isSameAs(root);
    }

    @Test
    void resolveMaxConcurrency_fallsBackToDefaultWhenInvalidOrEmpty() {
        repository.maxConcurrencyConfig = Optional.of("0");
        assertThat(repository.resolveMaxConcurrency())
                .isEqualTo(GitHubApiConcurrencyConfig.DEFAULT_MAX_CONCURRENCY);

        repository.maxConcurrencyConfig = Optional.of("");
        assertThat(repository.resolveMaxConcurrency())
                .isEqualTo(GitHubApiConcurrencyConfig.DEFAULT_MAX_CONCURRENCY);

        repository.maxConcurrencyConfig = Optional.empty();
        assertThat(repository.resolveMaxConcurrency())
                .isEqualTo(GitHubApiConcurrencyConfig.DEFAULT_MAX_CONCURRENCY);
    }

    private static Clock mutableUtcClock(AtomicReference<Instant> instantRef) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return instantRef.get();
            }
        };
    }

    private static CopilotSeatDto seat(String createdAt) {
        CopilotSeatDto seat = new CopilotSeatDto();
        seat.setCreatedAt(createdAt);
        return seat;
    }

    private static AiCreditUsageResponse buildResponse(double qty, double amount) {
        UsageItemDto dto = new UsageItemDto();
        dto.setProduct("Copilot");
        dto.setSku("AI Credits");
        dto.setModel("gpt-4o");
        dto.setUnitType("credits");
        dto.setGrossQuantity(qty);
        dto.setDiscountQuantity(qty);
        dto.setNetQuantity(qty);
        dto.setNetAmount(amount);

        AiCreditUsageResponse resp = new AiCreditUsageResponse();
        resp.setUsageItems(List.of(dto));
        return resp;
    }

    private static BudgetsResponse buildBudgetsResponse(BudgetDto... budgets) {
        return buildBudgetsResponse(false, budgets);
    }

    private static BudgetsResponse buildBudgetsResponse(boolean hasNextPage, BudgetDto... budgets) {
        BudgetsResponse response = new BudgetsResponse();
        response.setBudgets(List.of(budgets));
        response.setHasNextPage(hasNextPage);
        return response;
    }

    private static BudgetsResponse buildBudgetsResponseWithEffectiveBudget(
            BudgetDto effectiveBudget, BudgetDto... budgets) {
        BudgetsResponse response = buildBudgetsResponse(budgets);
        response.setEffectiveBudget(effectiveBudget);
        return response;
    }

    private static BudgetDto matchingBudget(double budgetUsd, boolean preventFurtherUsage) {
        BudgetDto budget = new BudgetDto();
        budget.setBudgetScope("organization");
        budget.setBudgetType("BundlePricing");
        budget.setBudgetProductSku("ai_credits");
        budget.setBudgetAmount(budgetUsd);
        budget.setPreventFurtherUsage(preventFurtherUsage);
        return budget;
    }

    private static BudgetDto universalBudget(String id, double budgetUsd, double consumedUsd) {
        BudgetDto budget = new BudgetDto();
        budget.setId(id);
        budget.setBudgetScope("multi_user_customer");
        budget.setBudgetType("BundlePricing");
        budget.setBudgetProductSku("ai_credits");
        budget.setBudgetAmount(budgetUsd);
        budget.setConsumedAmount(consumedUsd);
        budget.setPreventFurtherUsage(true);
        return budget;
    }

    private static BudgetDto effectiveBudget(String id, double budgetUsd, double consumedUsd) {
        BudgetDto budget = new BudgetDto();
        budget.setId(id);
        budget.setBudgetAmount(budgetUsd);
        budget.setConsumedAmount(consumedUsd);
        return budget;
    }

    private static BudgetDto userBudget(String login, double budgetUsd) {
        BudgetDto budget = new BudgetDto();
        budget.setId("user-" + login);
        budget.setBudgetScope("user");
        budget.setUser(login);
        budget.setBudgetType("BundlePricing");
        budget.setBudgetProductSku("ai_credits");
        budget.setBudgetAmount(budgetUsd);
        budget.setPreventFurtherUsage(true);
        return budget;
    }

    private static BudgetDto repositoryBudget() {
        BudgetDto budget = new BudgetDto();
        budget.setBudgetScope("repository");
        budget.setBudgetType("BundlePricing");
        budget.setBudgetProductSku("ai_credits");
        budget.setBudgetAmount(99.0);
        return budget;
    }

    /**
     * Build a WebApplicationException backed by a mocked Response.
     * Uses the real WebApplicationException(Response) constructor to avoid
     * nested mock()/when() calls that would leave an UnfinishedStubbing if
     * this helper were evaluated inside a thenThrow() argument.
     * Always call this method BEFORE starting any outer when() chain.
     */
    private WebApplicationException webAppException(int status) {
        Response.StatusType statusInfo = mock(Response.StatusType.class);
        lenient().when(statusInfo.getStatusCode()).thenReturn(status);
        lenient().when(statusInfo.getFamily()).thenReturn(Response.Status.Family.familyOf(status));
        lenient().when(statusInfo.getReasonPhrase()).thenReturn("Status " + status);

        Response resp = mock(Response.class);
        lenient().when(resp.getStatus()).thenReturn(status);
        lenient().when(resp.getStatusInfo()).thenReturn(statusInfo);
        return new WebApplicationException(resp);
    }
}
