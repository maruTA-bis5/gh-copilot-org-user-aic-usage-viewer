package io.github.marutabis5.copilotviewer.service;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.infrastructure.database.DatabaseUsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiUsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubBillingClient;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.AiCreditUsageResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.BudgetDto;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.BudgetsResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotBillingResponse;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotSeatDto;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.SeatBreakdownDto;
import io.github.marutabis5.copilotviewer.infrastructure.github.dto.UsageItemDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Optional;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link CopilotUsageService}.
 * The CDI injection of {@code GitHubApiUsageRepository} is fulfilled via Mockito;
 * {@code org} is assigned directly (same package, package-private field).
 */
@ExtendWith(MockitoExtension.class)
class CopilotUsageServiceTest {

    @Mock
    GitHubApiUsageRepository apiRepository;

    @Mock
    DatabaseUsageRepository databaseRepository;

    @InjectMocks
    CopilotUsageService service;

    private static final String TEST_ORG = "test-org";

    @BeforeEach
    void injectOrg() {
        service.org = TEST_ORG;
    }

    // =========================================================================
    // Happy path
    // =========================================================================

    @Test
    void findUsage_returns_report_from_database_repository_for_past_month() {
        YearMonth ym = YearMonth.of(2025, 1);
        MonthlyUsageReport expected = buildReport("octocat", ym, UsageDataSource.DATABASE);
        when(databaseRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(expected);

        MonthlyUsageReport result = service.findUsage("octocat", "2025-01", false);

        assertThat(result).isSameAs(expected);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        verify(databaseRepository).findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void findUsage_trims_login_whitespace() {
        YearMonth ym = YearMonth.of(2025, 1);
        MonthlyUsageReport expected = buildReport("octocat", ym, UsageDataSource.DATABASE);
        when(databaseRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(expected);

        service.findUsage("  octocat  ", "2025-01", false);

        verify(databaseRepository).findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym);
    }

    @Test
    void findUsage_empty_report_is_returned_without_error() {
        YearMonth ym = YearMonth.of(2025, 1);
        MonthlyUsageReport empty = new MonthlyUsageReport(
                TEST_ORG, "octocat", ym, List.of(), Instant.now(), ym.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.DATABASE);
        when(databaseRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(empty);

        MonthlyUsageReport result = service.findUsage("octocat", "2025-01", false);

        assertThat(result.isEmpty()).isTrue();
    }

    @Test
    void findUsage_forceRefresh_pastMonth_fetchesFromApiAndSaves() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        MonthlyUsageReport apiReport = buildReport("octocat", ym, UsageDataSource.API);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(apiReport);
        when(databaseRepository.save(apiReport)).thenReturn(apiReport);

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), true);

        assertThat(result).isSameAs(apiReport);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);
        verify(apiRepository).findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym);
        verify(databaseRepository).save(apiReport);
        verify(databaseRepository, never()).findByOrgAndUserAndMonth(anyString(), anyString(), any());
    }

    @Test
    void findUsage_forceRefresh_returnsWinningDatabaseSnapshotWhenSaveRejectsStaleReport() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        MonthlyUsageReport staleApiReport = buildReport("octocat", ym, UsageDataSource.API);
        MonthlyUsageReport newerDbReport = buildReport("octocat", ym, UsageDataSource.DATABASE);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(staleApiReport);
        when(databaseRepository.save(staleApiReport)).thenReturn(newerDbReport);

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), true);

        assertThat(result).isSameAs(newerDbReport);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
    }

    @Test
    void findUsage_forceRefreshPropagatesApiFailureWithoutTouchingCache() {
        YearMonth ym = YearMonth.of(2025, 1);
        GitHubApiException failure = new GitHubApiException(403, "Forbidden");
        lenient().when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym)).thenThrow(failure);

        assertThatThrownBy(() -> service.findUsage("octocat", ym.toString(), true)).isSameAs(failure);

        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgCreditPoolOverview_forceRefreshPropagatesSaveFailure() {
        YearMonth ym = YearMonth.of(2025, 1);
        OrgCreditPoolOverview apiOverview = emptyOverview(ym);
        IllegalStateException failure = new IllegalStateException("Database unavailable");
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(apiOverview);
        when(databaseRepository.save(apiOverview)).thenThrow(failure);

        assertThatThrownBy(() -> service.getOrgCreditPoolOverview(ym, true)).isSameAs(failure);

        verify(apiRepository).findOrgCreditPoolUsage(TEST_ORG, ym);
        verify(databaseRepository).save(apiOverview);
        verifyNoMoreInteractions(apiRepository, databaseRepository);
    }

    @Test
    void findUsage_forceRefresh_currentMonth_fetchesFromApiAndNeverPersists() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        MonthlyUsageReport apiReport = buildReport("octocat", ym, UsageDataSource.API);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(apiReport);
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG)).thenReturn(Optional.empty());

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), true);

        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);
        verify(apiRepository).findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym);
        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgDailyUsage_pastMonthUsesDatabaseCacheAndSkipsApi() {
        YearMonth ym = YearMonth.of(2025, 1);
        MonthlyUsageReport expected = buildOrgDailyReport(ym, UsageDataSource.DATABASE);
        when(databaseRepository.findOrgDailyUsage(TEST_ORG, ym)).thenReturn(expected);

        MonthlyUsageReport result = service.getOrgDailyUsage(ym, false);

        assertThat(result).isSameAs(expected);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        verify(databaseRepository).findOrgDailyUsage(TEST_ORG, ym);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void getOrgDailyUsage_pastMonthForceRefreshFetchesFromApiAndReturnsWinningSnapshot() {
        YearMonth ym = YearMonth.of(2025, 1);
        MonthlyUsageReport apiReport = buildOrgDailyReport(ym, UsageDataSource.API);
        MonthlyUsageReport winningDbReport = buildOrgDailyReport(ym, UsageDataSource.DATABASE);
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym)).thenReturn(apiReport);
        when(databaseRepository.saveOrgDailyUsage(apiReport)).thenReturn(winningDbReport);

        MonthlyUsageReport result = service.getOrgDailyUsage(ym, true);

        assertThat(result).isSameAs(winningDbReport);
        verify(apiRepository).findOrgDailyUsage(TEST_ORG, ym);
        verify(databaseRepository).saveOrgDailyUsage(apiReport);
        verify(databaseRepository, never()).findOrgDailyUsage(anyString(), any());
    }

    @Test
    void getOrgDailyUsage_currentMonthFetchesFromApiAndNeverPersists() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        MonthlyUsageReport expected = buildOrgDailyReport(ym, UsageDataSource.API);
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym)).thenReturn(expected);

        MonthlyUsageReport result = service.getOrgDailyUsage(ym, true);

        assertThat(result).isSameAs(expected);
        verify(apiRepository).findOrgDailyUsage(TEST_ORG, ym);
        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgCreditPoolPageData_pastMonthSkipsBillingAndUsesDatabaseCache() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth pastMonth = YearMonth.of(2026, 11);
        OrgCreditPoolOverview dbOverview = new OrgCreditPoolOverview(
                TEST_ORG, pastMonth, BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ZERO,
                null, null, false, Instant.EPOCH, UsageDataSource.DATABASE);
        MonthlyUsageReport dbDaily = buildOrgDailyReport(pastMonth, UsageDataSource.DATABASE);
        when(databaseRepository.findOrgCreditPoolUsage(TEST_ORG, pastMonth)).thenReturn(dbOverview);
        when(databaseRepository.findOrgDailyUsage(TEST_ORG, pastMonth)).thenReturn(dbDaily);

        CopilotUsageService.OrgCreditPoolPageData result =
                service.getOrgCreditPoolPageData(pastMonth, false);

        assertThat(result.overview().getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(result.overview().isPoolCapacityAvailable()).isFalse();
        assertThat(result.dailyUsageReport()).isSameAs(dbDaily);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void getOrgCreditPoolPageData_pastMonthForceRefreshRefreshesAndSavesBothWithoutBilling() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth pastMonth = YearMonth.of(2026, 11);
        OrgCreditPoolOverview apiOverview = emptyOverview(pastMonth);
        MonthlyUsageReport apiDaily = buildOrgDailyReport(pastMonth, UsageDataSource.API);
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, pastMonth)).thenReturn(apiOverview);
        when(apiRepository.findOrgDailyUsage(TEST_ORG, pastMonth)).thenReturn(apiDaily);
        when(databaseRepository.save(apiOverview)).thenReturn(apiOverview);
        when(databaseRepository.saveOrgDailyUsage(apiDaily)).thenReturn(apiDaily);

        CopilotUsageService.OrgCreditPoolPageData result =
                service.getOrgCreditPoolPageData(pastMonth, true);

        assertThat(result.overview().getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(result.overview().isPoolCapacityAvailable()).isFalse();
        assertThat(result.dailyUsageReport()).isSameAs(apiDaily);
        verify(apiRepository, never()).findCopilotBillingInfo(anyString());
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(databaseRepository).save(apiOverview);
        verify(databaseRepository).saveOrgDailyUsage(apiDaily);
    }

    @Test
    void getOrgCreditPoolPageData_pastMonthForceRefreshPreservesOverviewWhenDailyFails() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth pastMonth = YearMonth.of(2026, 11);
        OrgCreditPoolOverview apiOverview = emptyOverview(pastMonth);
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, pastMonth)).thenReturn(apiOverview);
        when(databaseRepository.save(apiOverview)).thenReturn(apiOverview);
        when(apiRepository.findOrgDailyUsage(TEST_ORG, pastMonth))
                .thenThrow(new GitHubApiException(503, "Unavailable"));

        CopilotUsageService.OrgCreditPoolPageData result =
                service.getOrgCreditPoolPageData(pastMonth, true);

        assertThat(result.overview().getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(result.isChartUnavailable()).isTrue();
        assertThat(result.chartErrorDetail()).contains("503", "Unavailable");
        verify(databaseRepository).save(apiOverview);
        verify(databaseRepository, never()).saveOrgDailyUsage(any());
    }

    @Test
    void getOrgCreditPoolPageData_runsOverviewAndDailyUsageInParallel() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        CountDownLatch bothEntered = new CountDownLatch(2);
        MonthlyUsageReport expectedDaily = buildOrgDailyReport(ym);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1)));
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    bothEntered.countDown();
                    if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Overview and daily usage did not run in parallel");
                    }
                    return emptyOverview(ym);
                });
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    bothEntered.countDown();
                    if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Daily usage and overview did not run in parallel");
                    }
                    return expectedDaily;
                });

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            service.executorServiceOverride = executor;
            CopilotUsageService.OrgCreditPoolPageData result = service.getOrgCreditPoolPageData(ym, false);

            assertThat(result.overview()).isNotNull();
            assertThat(result.overview().isPoolCapacityAvailable()).isTrue();
            assertThat(result.dailyUsageReport()).isSameAs(expectedDaily);
            assertThat(executor.isShutdown()).isFalse();
        } finally {
            service.executorServiceOverride = null;
        }
    }

    @Test
    void getOrgCreditPoolPageData_missingOrInvalidBillingSkipsDailyUsage() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getOrgCreditPoolPageData(ym, false))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(404);
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(apiRepository, never()).findOrgCreditPoolUsage(anyString(), any());
        verify(apiRepository, never()).findOrgDailyUsage(anyString(), any());

        reset(apiRepository);
        GitHubApiException forbidden = new GitHubApiException(403, "Forbidden");
        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenThrow(forbidden);
        assertThatThrownBy(() -> service.getOrgCreditPoolPageData(ym, false)).isSameAs(forbidden);
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(apiRepository, never()).findOrgCreditPoolUsage(anyString(), any());
        verify(apiRepository, never()).findOrgDailyUsage(anyString(), any());

        reset(apiRepository);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(1, "unknown")));
        assertThatThrownBy(() -> service.getOrgCreditPoolPageData(ym, false))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(422);
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(apiRepository, never()).findOrgCreditPoolUsage(anyString(), any());
        verify(apiRepository, never()).findOrgDailyUsage(anyString(), any());
    }

    @Test
    void getOrgCreditPoolPageData_rejectedSecondSubmissionCancelsFirstTask() throws InterruptedException {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch firstInterrupted = new CountDownLatch(1);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenAnswer(inv -> {
                    firstStarted.countDown();
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        firstInterrupted.countDown();
                        Thread.currentThread().interrupt();
                    }
                    return List.of(ym.atDay(1));
                });

        ExecutorService delegate = Executors.newVirtualThreadPerTaskExecutor();
        AtomicInteger submissions = new AtomicInteger();
        ExecutorService rejectingSecond = new AbstractExecutorService() {
            private boolean shutdown;

            @Override
            public void execute(Runnable command) {
                if (submissions.incrementAndGet() == 1) {
                    delegate.execute(command);
                    return;
                }
                try {
                    if (!firstStarted.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for first task to start");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for first task", ex);
                }
                throw new RejectedExecutionException("executor saturated");
            }

            @Override public void shutdown() { shutdown = true; delegate.shutdown(); }
            @Override public List<Runnable> shutdownNow() { shutdown = true; return delegate.shutdownNow(); }
            @Override public boolean isShutdown() { return shutdown; }
            @Override public boolean isTerminated() { return shutdown && delegate.isTerminated(); }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                return delegate.awaitTermination(timeout, unit);
            }
        };

        service.executorServiceOverride = rejectingSecond;
        try {
            assertThatThrownBy(() -> service.getOrgCreditPoolPageData(ym, false))
                    .isInstanceOf(RejectedExecutionException.class)
                    .hasMessageContaining("executor saturated");
            assertThat(firstInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            service.executorServiceOverride = null;
            delegate.shutdownNow();
        }
    }

    @Test
    void getOrgCreditPoolPageData_overviewErrorCancelsInFlightDailyUsage() throws InterruptedException {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        GitHubApiException failure = new GitHubApiException(503, "Unavailable");
        CountDownLatch dailyStarted = new CountDownLatch(1);
        CountDownLatch dailyInterrupted = new CountDownLatch(1);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1)));
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    dailyStarted.countDown();
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        dailyInterrupted.countDown();
                        Thread.currentThread().interrupt();
                    }
                    return buildOrgDailyReport(ym);
                });
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    if (!dailyStarted.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for daily usage task to start");
                    }
                    throw failure;
                });

        assertThatThrownBy(() -> service.getOrgCreditPoolPageData(ym, false)).isSameAs(failure);
        assertThat(dailyInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void getOrgCreditPoolPageData_dailyUsageGitHubApiErrorPreservesOverview() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        GitHubApiException failure = new GitHubApiException(403, "Forbidden");
        CountDownLatch dailyFailed = new CountDownLatch(1);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1)));
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    if (!dailyFailed.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for daily failure");
                    }
                    return emptyOverview(ym);
                });
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    dailyFailed.countDown();
                    throw failure;
                });

        CopilotUsageService.OrgCreditPoolPageData result = service.getOrgCreditPoolPageData(ym, false);

        assertThat(result.overview()).isNotNull();
        assertThat(result.overview().isPoolCapacityAvailable()).isTrue();
        assertThat(result.dailyUsageReport()).isNull();
        assertThat(result.isChartUnavailable()).isTrue();
        assertThat(result.chartErrorDetail()).contains("403", "Forbidden");
    }

    @Test
    void getOrgCreditPoolPageData_dailyUsageUnexpectedRuntimeExceptionPreservesOverview() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1)));
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenReturn(emptyOverview(ym));
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym))
                .thenThrow(new IllegalStateException("boom-secret-detail"));

        CopilotUsageService.OrgCreditPoolPageData result = service.getOrgCreditPoolPageData(ym, false);

        assertThat(result.overview()).isNotNull();
        assertThat(result.dailyUsageReport()).isNull();
        assertThat(result.isChartUnavailable()).isTrue();
        assertThat(result.chartErrorDetail())
                .contains("unexpected error")
                .doesNotContain("boom-secret-detail");
    }

    @Test
    void getOrgCreditPoolPageData_dailyUsageFatalErrorCancelsOverviewAndPropagates() throws InterruptedException {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        AssertionError fatal = new AssertionError("fatal error");
        CountDownLatch overviewStarted = new CountDownLatch(1);
        CountDownLatch overviewInterrupted = new CountDownLatch(1);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1)));
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    overviewStarted.countDown();
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        overviewInterrupted.countDown();
                        Thread.currentThread().interrupt();
                    }
                    return emptyOverview(ym);
                });
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    if (!overviewStarted.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for overview task to start");
                    }
                    throw fatal;
                });

        assertThatThrownBy(() -> service.getOrgCreditPoolPageData(ym, false)).isSameAs(fatal);
        assertThat(overviewInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void getOrgCreditPoolPageData_rethrowsOverviewErrorEvenIfDailyUsageFailedFirst() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        GitHubApiException dailyFailure = new GitHubApiException(500, "Daily failed");
        GitHubApiException overviewFailure = new GitHubApiException(503, "Overview failed");
        CountDownLatch dailyFailed = new CountDownLatch(1);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1)));
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    dailyFailed.countDown();
                    throw dailyFailure;
                });
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    if (!dailyFailed.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for daily failure");
                    }
                    throw overviewFailure;
                });

        assertThatThrownBy(() -> service.getOrgCreditPoolPageData(ym, false)).isSameAs(overviewFailure);
    }

    @Test
    void getOrgCreditPoolOverview_skipsSeatsWhenUtcMonthRollsOverDuringBillingLookup() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        service.clock = mutableUtcClock(nowRef);
        YearMonth ym = YearMonth.of(2026, 12);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenAnswer(inv -> {
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return Optional.of(new CopilotBillingInfo(2, "business"));
                });
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(emptyOverview(ym));

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, false);

        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getTotalPoolCapacity()).isNull();
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgCreditPoolOverview_rolloverDuringBillingWithForceRefreshUsesApiWithoutPersisting() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        service.clock = mutableUtcClock(nowRef);
        YearMonth ym = YearMonth.of(2026, 12);
        OrgCreditPoolOverview rawApi = emptyOverview(ym);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenAnswer(inv -> {
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return Optional.of(new CopilotBillingInfo(2, "business"));
                });
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(rawApi);

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, true);

        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getTotalPoolCapacity()).isNull();
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(apiRepository).findOrgCreditPoolUsage(TEST_ORG, ym);
        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgCreditPoolOverview_dropsCapacityWhenUtcMonthRollsOverDuringSeatLookup() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        service.clock = mutableUtcClock(nowRef);
        YearMonth ym = YearMonth.of(2026, 12);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenAnswer(inv -> {
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return List.of(ym.atDay(1));
                });
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(emptyOverview(ym));

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, false);

        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getTotalPoolCapacity()).isNull();
        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgCreditPoolPageData_skipsSeatsWhenUtcMonthRollsOverDuringBillingLookup() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        service.clock = mutableUtcClock(nowRef);
        YearMonth ym = YearMonth.of(2026, 12);
        MonthlyUsageReport daily = buildOrgDailyReport(ym);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenAnswer(inv -> {
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return Optional.of(new CopilotBillingInfo(2, "business"));
                });
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(emptyOverview(ym));
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym)).thenReturn(daily);

        CopilotUsageService.OrgCreditPoolPageData result = service.getOrgCreditPoolPageData(ym, false);

        assertThat(result.overview().isPoolCapacityAvailable()).isFalse();
        assertThat(result.overview().getTotalPoolCapacity()).isNull();
        assertThat(result.dailyUsageReport()).isSameAs(daily);
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgCreditPoolPageData_dropsCapacityWhenUtcMonthRollsOverDuringSeatLookup() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        service.clock = mutableUtcClock(nowRef);
        YearMonth ym = YearMonth.of(2026, 12);
        MonthlyUsageReport daily = buildOrgDailyReport(ym);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenAnswer(inv -> {
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return List.of(ym.atDay(1));
                });
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(emptyOverview(ym));
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym)).thenReturn(daily);

        CopilotUsageService.OrgCreditPoolPageData result = service.getOrgCreditPoolPageData(ym, false);

        assertThat(result.overview().isPoolCapacityAvailable()).isFalse();
        assertThat(result.overview().getTotalPoolCapacity()).isNull();
        assertThat(result.dailyUsageReport()).isSameAs(daily);
        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgCreditPoolPageData_dropsCapacityWhenUtcMonthRollsOverDuringDailyUsage() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        service.clock = mutableUtcClock(nowRef);
        YearMonth ym = YearMonth.of(2026, 12);
        MonthlyUsageReport daily = buildOrgDailyReport(ym);

        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1)));
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenReturn(emptyOverview(ym));
        when(apiRepository.findOrgDailyUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    // Runs synchronously after overview task has already returned with non-null capacity.
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return daily;
                });

        // Synchronous inline executor runs overview completely to completion before starting daily usage.
        ExecutorService synchronousExecutor = new AbstractExecutorService() {
            private boolean shutdown;
            @Override public void execute(Runnable command) { command.run(); }
            @Override public void shutdown() { shutdown = true; }
            @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
            @Override public boolean isShutdown() { return shutdown; }
            @Override public boolean isTerminated() { return shutdown; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        };

        service.executorServiceOverride = synchronousExecutor;
        try {
            CopilotUsageService.OrgCreditPoolPageData result = service.getOrgCreditPoolPageData(ym, false);

            assertThat(result.overview().isPoolCapacityAvailable()).isFalse();
            assertThat(result.overview().getTotalPoolCapacity()).isNull();
            assertThat(result.overview().getDataSource()).isEqualTo(UsageDataSource.API);
            assertThat(result.dailyUsageReport()).isSameAs(daily);
            verifyNoInteractions(databaseRepository);
        } finally {
            service.executorServiceOverride = null;
        }
    }

    @Test
    void getOrgCreditPoolPageData_rejectsNullAndFutureMonthsWithoutCallingRepository() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);

        assertThatThrownBy(() -> service.getOrgCreditPoolPageData(null, false))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> service.getOrgCreditPoolPageData(YearMonth.of(2027, 1), false))
                .isInstanceOf(ValidationException.class)
                .hasMessageContaining("Future");
        verifyNoInteractions(apiRepository, databaseRepository);
    }

    @Test
    void getOrgCreditPoolPageData_concurrentQueriesDoNotStarveWithSeparateFiniteExecutors() throws Exception {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        GitHubBillingClient billingClient = mock(GitHubBillingClient.class);

        when(billingClient.getAiCreditUsage(eq(TEST_ORG), eq(2026), eq(12), anyInt(), isNull()))
                .thenAnswer(inv -> {
                    UsageItemDto item = new UsageItemDto();
                    item.setProduct("Copilot");
                    item.setSku("AI Credits");
                    item.setModel("gpt-4o");
                    item.setUnitType("credits");
                    item.setGrossQuantity(10.0);
                    item.setNetQuantity(10.0);
                    AiCreditUsageResponse response = new AiCreditUsageResponse();
                    response.setUsageItems(List.of(item));
                    return response;
                });
        when(billingClient.getAiCreditUsage(eq(TEST_ORG), eq(2026), eq(12), isNull()))
                .thenReturn(new AiCreditUsageResponse());
        when(billingClient.getBudgets(eq(TEST_ORG), eq(100), eq(1), isNull(), isNull()))
                .thenReturn(new BudgetsResponse());
        when(billingClient.getCopilotBilling(TEST_ORG))
                .thenAnswer(inv -> {
                    SeatBreakdownDto breakdown = new SeatBreakdownDto();
                    breakdown.setTotal(1);
                    CopilotBillingResponse response = new CopilotBillingResponse();
                    response.setPlanType("business");
                    response.setSeatBreakdown(breakdown);
                    return response;
                });
        when(billingClient.getCopilotSeats(TEST_ORG, 100, 1))
                .thenAnswer(inv -> {
                    CopilotSeatDto seat = new CopilotSeatDto();
                    seat.setCreatedAt("2026-01-01T00:00:00Z");
                    io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotSeatsResponse response =
                            new io.github.marutabis5.copilotviewer.infrastructure.github.dto.CopilotSeatsResponse();
                    response.setSeats(List.of(seat));
                    return response;
                });

        ExecutorService coordinatorExecutor = Executors.newFixedThreadPool(2);
        ExecutorService leafExecutor = Executors.newFixedThreadPool(2);
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            GitHubApiUsageRepository realRepo = new GitHubApiUsageRepository();
            setField(realRepo, "billingClient", billingClient);
            setField(realRepo, "self", realRepo);
            setField(realRepo, "executorServiceOverride", leafExecutor);
            setField(realRepo, "clock", fixedClock);
            setField(realRepo, "maxConcurrencyConfig", Optional.of("1"));
            invokeMethod(realRepo, "initConcurrency");

            CopilotUsageService isolatedService = new CopilotUsageService();
            isolatedService.apiRepository = realRepo;
            isolatedService.org = TEST_ORG;
            isolatedService.executorServiceOverride = coordinatorExecutor;
            isolatedService.clock = fixedClock;

            int queryCount = 4;
            CountDownLatch ready = new CountDownLatch(queryCount);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<CopilotUsageService.OrgCreditPoolPageData>> futures = new ArrayList<>(queryCount);
            for (int i = 0; i < queryCount; i++) {
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for concurrent callers");
                    }
                    return isolatedService.getOrgCreditPoolPageData(ym, false);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (int i = 0; i < queryCount; i++) {
                CopilotUsageService.OrgCreditPoolPageData data = futures.get(i).get(5, TimeUnit.SECONDS);
                assertThat(data.overview().isPoolCapacityAvailable()).isTrue();
                assertThat(data.dailyUsageReport().getDailyUsages()).hasSize(3);
                assertThat(data.dailyUsageReport().getTotalGrossQuantity()).isEqualTo(30.0);
            }
        } finally {
            callers.shutdownNow();
            coordinatorExecutor.shutdownNow();
            leafExecutor.shutdownNow();
        }
    }

    // =========================================================================
    // Validation failures – repository must never be called
    // =========================================================================

    @Test
    void findUsage_blank_login_throws_ValidationException() {
        assertThatThrownBy(() -> service.findUsage("", "2025-01", false))
                .isInstanceOf(ValidationException.class);
        verifyNoInteractions(apiRepository, databaseRepository);
    }

    @Test
    void findUsage_future_month_throws_ValidationException() {
        String futureMonth = YearMonth.now(ZoneOffset.UTC).plusMonths(1).toString();
        assertThatThrownBy(() -> service.findUsage("octocat", futureMonth, false))
                .isInstanceOf(ValidationException.class)
                .hasMessageContaining("Future");
        verifyNoInteractions(apiRepository, databaseRepository);
    }

    @Test
    void findUsage_bad_yearMonth_format_throws_ValidationException() {
        assertThatThrownBy(() -> service.findUsage("octocat", "06-2025", false))
                .isInstanceOf(ValidationException.class);
        verifyNoInteractions(apiRepository, databaseRepository);
    }

    // =========================================================================
    // Error propagation
    // =========================================================================

    @Test
    void findUsage_propagates_GitHubApiException() {
        YearMonth ym = YearMonth.of(2025, 1);
        when(databaseRepository.findByOrgAndUserAndMonth(anyString(), anyString(), any()))
                .thenThrow(new GitHubApiException(403, "Forbidden"));

        assertThatThrownBy(() -> service.findUsage("octocat", "2025-01", false))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus())
                .isEqualTo(403);
    }

    @Test
    void getOrgCreditPoolOverview_preserves_budget_information() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1), ym.minusMonths(1).atDay(10)));
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenReturn(new OrgCreditPoolOverview(
                        TEST_ORG,
                        ym,
                        BigDecimal.valueOf(30),
                        BigDecimal.valueOf(20),
                        BigDecimal.valueOf(12),
                        BigDecimal.valueOf(6),
                        null,
                        BigDecimal.valueOf(1000),
                        true,
                        Instant.EPOCH,
                        UsageDataSource.API));

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, false);

        assertThat(result.isPoolCapacityAvailable()).isTrue();
        assertThat(result.getTotalPoolCapacity()).isEqualByComparingTo(
                PoolCapacityCalculator.calculatePoolCapacity("business", 2, ym));
        assertThat(result.getAdditionalBudgetCredits()).isEqualByComparingTo("1000");
        assertThat(result.isPreventFurtherUsage()).isTrue();
        assertThat(result.getAdditionalCreditsUsedWithinBudget()).isEqualByComparingTo("12");
        assertThat(result.getRemainingAdditionalCredits()).isEqualByComparingTo("988");
        assertThat(result.getCreditBudgetOverage()).isEqualByComparingTo("0");
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    @Test
    void getOrgCreditPoolOverview_sumsProratedCreditsPerSeat() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(3, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1), ym.atDay(2), ym.atDay(2)));
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenReturn(emptyOverview(ym));

        int fullCredits = !ym.isBefore(YearMonth.of(2026, 6)) && !ym.isAfter(YearMonth.of(2026, 8))
                ? 3000 : 1900;
        int proratedCredits = fullCredits * (ym.lengthOfMonth() - 1) / ym.lengthOfMonth();
        assertThat(service.getOrgCreditPoolOverview(ym, false).getTotalPoolCapacity())
                .isEqualByComparingTo(BigDecimal.valueOf(fullCredits + 2L * proratedCredits));
    }

    @Test
    void getOrgCreditPoolOverview_pastMonthSkipsBillingAndSeatsAndLeavesCapacityUnavailable() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        when(databaseRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenReturn(new OrgCreditPoolOverview(
                        TEST_ORG, ym, BigDecimal.valueOf(30), BigDecimal.valueOf(20),
                        BigDecimal.valueOf(12), BigDecimal.valueOf(6), null,
                        BigDecimal.valueOf(1000), true, Instant.EPOCH, UsageDataSource.DATABASE));

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, false);

        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(result.getTotalPoolCapacity()).isNull();
        assertThat(result.getRemainingPool()).isNull();
        assertThat(result.getUsageRatePercent()).isNull();
        assertThat(result.getTotalGrossQuantity()).isEqualByComparingTo("30");
        assertThat(result.getTotalDiscountQuantity()).isEqualByComparingTo("20");
        assertThat(result.getTotalNetQuantity()).isEqualByComparingTo("12");
        assertThat(result.getTotalNetAmount()).isEqualByComparingTo("6");
        assertThat(result.getAdditionalBudgetCredits()).isEqualByComparingTo("1000");
        assertThat(result.getAdditionalCreditsUsedWithinBudget()).isEqualByComparingTo("12");
        assertThat(result.getRemainingAdditionalCredits()).isEqualByComparingTo("988");
        assertThat(result.getAdditionalBudgetUsageRatePercent()).isEqualByComparingTo("1.2");
        assertThat(result.getCreditBudgetOverage()).isZero();
        assertThat(result.isPreventFurtherUsage()).isTrue();
        assertThat(result.getFetchedAt()).isEqualTo(Instant.EPOCH);
        verify(databaseRepository).findOrgCreditPoolUsage(TEST_ORG, ym);
        verifyNoInteractions(apiRepository);
    }

    @Test
    void getOrgCreditPoolOverview_forceRefresh_pastMonth_fetchesFromApiAndSaves() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        OrgCreditPoolOverview rawApi = new OrgCreditPoolOverview(
                TEST_ORG, ym, BigDecimal.valueOf(30), BigDecimal.valueOf(20),
                BigDecimal.valueOf(12), BigDecimal.valueOf(6), null,
                BigDecimal.valueOf(1000), true, Instant.EPOCH, UsageDataSource.API);
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(rawApi);
        when(databaseRepository.save(rawApi)).thenReturn(rawApi);

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, true);

        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(result.isPoolCapacityAvailable()).isFalse();
        verify(apiRepository).findOrgCreditPoolUsage(TEST_ORG, ym);
        verify(apiRepository, never()).findCopilotBillingInfo(anyString());
        verify(databaseRepository).save(rawApi);
        verify(databaseRepository, never()).findOrgCreditPoolUsage(anyString(), any());
    }

    @Test
    void getOrgCreditPoolOverview_forceRefresh_returnsWinningDatabaseSnapshotWhenSaveRejectsStaleOverview() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        OrgCreditPoolOverview staleApi = new OrgCreditPoolOverview(
                TEST_ORG, ym, BigDecimal.valueOf(10), BigDecimal.valueOf(5),
                BigDecimal.valueOf(5), BigDecimal.valueOf(1), null,
                null, false, Instant.parse("2026-01-01T00:00:00Z"), UsageDataSource.API);
        OrgCreditPoolOverview newerDb = new OrgCreditPoolOverview(
                TEST_ORG, ym, BigDecimal.valueOf(40), BigDecimal.valueOf(25),
                BigDecimal.valueOf(15), BigDecimal.valueOf(7), null,
                BigDecimal.valueOf(500), true, Instant.parse("2026-01-02T00:00:00Z"), UsageDataSource.DATABASE);
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(staleApi);
        when(databaseRepository.save(staleApi)).thenReturn(newerDb);

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, true);

        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(result.getTotalGrossQuantity()).isEqualByComparingTo("40");
        assertThat(result.getAdditionalBudgetCredits()).isEqualByComparingTo("500");
        assertThat(result.isPreventFurtherUsage()).isTrue();
        assertThat(result.getFetchedAt()).isEqualTo(Instant.parse("2026-01-02T00:00:00Z"));
        assertThat(result.isPoolCapacityAvailable()).isFalse();
        verify(apiRepository, never()).findCopilotBillingInfo(anyString());
    }

    @Test
    void getOrgCreditPoolOverview_forceRefresh_currentMonth_neverPersists() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(0, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG)).thenReturn(List.of());
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(emptyOverview(ym));

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, true);

        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);
        verify(apiRepository).findOrgCreditPoolUsage(TEST_ORG, ym);
        verifyNoInteractions(databaseRepository);
    }

    @Test
    void getOrgCreditPoolOverview_currentMonthWithNoSeatsHasZeroCapacity() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(0, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG)).thenReturn(List.of());
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(emptyOverview(ym));

        OrgCreditPoolOverview result = service.getOrgCreditPoolOverview(ym, false);

        assertThat(result.isPoolCapacityAvailable()).isTrue();
        assertThat(result.getTotalPoolCapacity()).isZero();
        assertThat(result.getRemainingPool()).isZero();
        assertThat(result.getUsageRatePercent()).isZero();
    }

    @Test
    void findUsage_returnsAllocationForQueriedUserEvenWithoutUsage() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "new-user", ym))
                .thenReturn(new MonthlyUsageReport(
                        TEST_ORG, "new-user", ym, List.of(), Instant.EPOCH, ym.atEndOfMonth(),
                        null, false, null, null, false, false, false, UsageDataSource.API));
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDate(TEST_ORG, "new-user"))
                .thenReturn(Optional.of(ym.atDay(2)));

        MonthlyUsageReport result = service.findUsage("new-user", ym.toString(), false);

        assertThat(result.getIncludedCredits()).isEqualByComparingTo(
                PoolCapacityCalculator.calculateSeatCredits("business", ym.atDay(2), ym));
        assertThat(result.getTotalDiscountQuantity()).isZero();
        assertThat(result.isEmpty()).isTrue();
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
    }

    @Test
    void findUsage_preservesApplicableBudgetWhenAddingSeatAllocation() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        MonthlyUsageReport report = new MonthlyUsageReport(
                TEST_ORG, "octocat", ym, List.of(), Instant.EPOCH, ym.atEndOfMonth(),
                null, false, BigDecimal.valueOf(1000), BigDecimal.valueOf(250), true, false, true,
                UsageDataSource.API);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(report);
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG)).thenReturn(Optional.empty());

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), false);

        assertThat(result.getUserBudgetCapacityCredits()).isEqualByComparingTo("1000");
        assertThat(result.getUserBudgetConsumedCredits()).isEqualByComparingTo("250");
        assertThat(result.getRemainingUserBudgetCredits()).isEqualByComparingTo("750");
        assertThat(result.getUserBudgetUsageRatePercent()).isEqualByComparingTo("25");
        assertThat(result.isUniversalBudget()).isTrue();
        assertThat(result.isPreventFurtherUserBudgetUsage()).isTrue();
    }

    @Test
    void findUsage_preservesUnavailableBudgetLookupWhenAddingSeatAllocation() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        MonthlyUsageReport report = new MonthlyUsageReport(
                TEST_ORG, "octocat", ym, List.of(), Instant.EPOCH, ym.atEndOfMonth(),
                null, false, null, null, false, true, false, UsageDataSource.API);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(report);
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG)).thenReturn(Optional.empty());

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), false);

        assertThat(result.isUserBudgetLookupUnavailable()).isTrue();
        assertThat(result.isUserBudgetSet()).isFalse();
    }

    @Test
    void findUsage_existingUserReceivesFullAllocation() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "existing", ym))
                .thenReturn(buildReport("existing", ym));
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDate(TEST_ORG, "existing"))
                .thenReturn(Optional.of(ym.minusMonths(1).atDay(1)));

        assertThat(service.findUsage("existing", ym.toString(), false).getIncludedCredits())
                .isEqualByComparingTo(PoolCapacityCalculator.calculatePoolCapacity("business", 1, ym));
    }

    @Test
    void findUsage_withoutSeatHasNoAllocation() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "no-seat", ym))
                .thenReturn(buildReport("no-seat", ym));
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(0, "business")));
        when(apiRepository.findCopilotSeatAssignmentDate(TEST_ORG, "no-seat"))
                .thenReturn(Optional.empty());

        MonthlyUsageReport report = service.findUsage("no-seat", ym.toString(), false);

        assertThat(report.getIncludedCredits()).isZero();
        assertThat(report.isIncludedCreditsUnavailable()).isFalse();
    }

    @Test
    void findUsage_withoutBillingInfoPreservesUsageAndMarksAllocationUnavailable() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        MonthlyUsageReport original = buildReport("octocat", ym);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(original);
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG)).thenReturn(Optional.empty());

        MonthlyUsageReport report = service.findUsage("octocat", ym.toString(), false);

        assertThat(report.getIncludedCredits()).isNull();
        assertThat(report.isIncludedCreditsUnavailable()).isTrue();
        assertThat(report.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(report.getOrg()).isEqualTo(original.getOrg());
        assertThat(report.getLogin()).isEqualTo(original.getLogin());
        assertThat(report.getYearMonth()).isEqualTo(original.getYearMonth());
        assertThat(report.getFetchedAt()).isEqualTo(original.getFetchedAt());
        assertThat(report.getDailyUsages()).isEqualTo(original.getDailyUsages());
        assertThat(report.getTotalGrossQuantity()).isEqualTo(100);
        verify(apiRepository, never()).findCopilotSeatAssignmentDate(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 429, 500})
    void findUsage_propagatesOtherBillingErrors(int status) {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        lenient().when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(buildReport("octocat", ym));
        GitHubApiException failure = new GitHubApiException(status, "Billing API failed");
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG)).thenThrow(failure);

        assertThatThrownBy(() -> service.findUsage("octocat", ym.toString(), false)).isSameAs(failure);
        verify(apiRepository, never()).findCopilotSeatAssignmentDate(anyString(), anyString());
    }

    @Test
    void findUsage_propagatesUnrecognizedPlanType() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        lenient().when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(buildReport("octocat", ym));
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(1, "unknown")));

        assertThatThrownBy(() -> service.findUsage("octocat", ym.toString(), false))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(422);
        verify(apiRepository, never()).findCopilotSeatAssignmentDate(anyString(), anyString());
    }

    @Test
    void findUsage_doesNotEstimatePastAllocationFromCurrentSeats() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        when(databaseRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(buildReport("octocat", ym, UsageDataSource.DATABASE));

        MonthlyUsageReport report = service.findUsage("octocat", ym.toString(), false);

        assertThat(report.getIncludedCredits()).isNull();
        assertThat(report.isIncludedCreditsUnavailable()).isFalse();
        assertThat(report.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        verify(apiRepository, never()).findCopilotBillingInfo(anyString());
        verify(apiRepository, never()).findCopilotBillingInfoForPerUser(anyString());
        verify(apiRepository, never()).findCopilotSeatAssignmentDate(anyString(), anyString());
    }

    @Test
    void getOrgCreditPoolOverview_currentMonthWithoutBillingInfoFails() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getOrgCreditPoolOverview(ym, false))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(404);
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(apiRepository, never()).findOrgCreditPoolUsage(anyString(), any());
    }

    @Test
    void getOrgCreditPoolOverview_currentMonthValidatesPlan() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(1, "unknown")));

        assertThatThrownBy(() -> service.getOrgCreditPoolOverview(ym, false))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(422);
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(apiRepository, never()).findOrgCreditPoolUsage(anyString(), any());
    }

    @Test
    void getOrgCreditPoolOverview_currentMonthPropagatesBillingApiFailure() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        GitHubApiException failure = new GitHubApiException(403, "Forbidden");
        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenThrow(failure);

        assertThatThrownBy(() -> service.getOrgCreditPoolOverview(ym, false)).isSameAs(failure);
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(apiRepository, never()).findOrgCreditPoolUsage(anyString(), any());
    }

    @Test
    void getOrgCreditPoolOverview_propagatesSeatApiFailure() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenThrow(new GitHubApiException(403, "Forbidden"));

        assertThatThrownBy(() -> service.getOrgCreditPoolOverview(ym, false))
                .isInstanceOf(GitHubApiException.class)
                .extracting(e -> ((GitHubApiException) e).getHttpStatus()).isEqualTo(403);
        verify(apiRepository, never()).findOrgCreditPoolUsage(anyString(), any());
    }

    @Test
    void findUsage_currentMonthRunsUsageAndBillingInParallel() {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        CountDownLatch bothEntered = new CountDownLatch(2);
        MonthlyUsageReport usage = new MonthlyUsageReport(
                TEST_ORG, "octocat", ym, buildReport("octocat", ym).getDailyUsages(), Instant.EPOCH,
                ym.atEndOfMonth(),
                null, false, BigDecimal.valueOf(1000), BigDecimal.valueOf(200), false, false, true,
                UsageDataSource.API);

        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenAnswer(inv -> {
                    bothEntered.countDown();
                    if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Usage and billing did not execute in parallel");
                    }
                    return usage;
                });
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenAnswer(inv -> {
                    bothEntered.countDown();
                    if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Billing and usage did not execute in parallel");
                    }
                    return Optional.of(new CopilotBillingInfo(2, "business"));
                });
        when(apiRepository.findCopilotSeatAssignmentDate(TEST_ORG, "octocat"))
                .thenReturn(Optional.of(ym.atDay(1)));

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            service.executorServiceOverride = executor;
            MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), false);

            assertThat(result.getTotalGrossQuantity()).isEqualTo(100);
            assertThat(result.getUserBudgetCapacityCredits()).isEqualByComparingTo("1000");
            assertThat(result.getIncludedCredits()).isEqualByComparingTo(
                    PoolCapacityCalculator.calculateSeatCredits("business", ym.atDay(1), ym));
            assertThat(executor.isShutdown()).isFalse();
        } finally {
            service.executorServiceOverride = null;
        }
    }

    @Test
    void findUsage_billingErrorCancelsInFlightUsageLookup() throws InterruptedException {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        GitHubApiException failure = new GitHubApiException(503, "Unavailable");
        CountDownLatch usageStarted = new CountDownLatch(1);
        CountDownLatch usageInterrupted = new CountDownLatch(1);

        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenAnswer(inv -> {
                    usageStarted.countDown();
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        usageInterrupted.countDown();
                        Thread.currentThread().interrupt();
                    }
                    return buildReport("octocat", ym);
                });
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenAnswer(inv -> {
                    if (!usageStarted.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for usage task to start");
                    }
                    throw failure;
                });

        assertThatThrownBy(() -> service.findUsage("octocat", ym.toString(), false))
                .isSameAs(failure);
        assertThat(usageInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void findUsage_usageErrorCancelsInFlightBillingLookup() throws InterruptedException {
        service.clock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        GitHubApiException failure = new GitHubApiException(500, "Server error");
        CountDownLatch billingStarted = new CountDownLatch(1);
        CountDownLatch billingInterrupted = new CountDownLatch(1);

        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenAnswer(inv -> {
                    if (!billingStarted.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for billing task to start");
                    }
                    throw failure;
                });
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenAnswer(inv -> {
                    billingStarted.countDown();
                    try {
                        new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        billingInterrupted.countDown();
                        Thread.currentThread().interrupt();
                    }
                    return Optional.of(new CopilotBillingInfo(2, "business"));
                });

        assertThatThrownBy(() -> service.findUsage("octocat", ym.toString(), false))
                .isSameAs(failure);
        assertThat(billingInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void findUsage_dropsIncludedCreditsWhenUtcMonthChangesBeforeCompletion() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        service.clock = mutableUtcClock(nowRef);
        YearMonth ym = YearMonth.of(2026, 12);
        LocalDate cutoff = LocalDate.of(2026, 12, 31);
        MonthlyUsageReport usage = new MonthlyUsageReport(
                TEST_ORG, "octocat", ym, buildReport("octocat", ym).getDailyUsages(),
                Instant.parse("2027-01-01T00:00:00Z"), cutoff,
                null, false, BigDecimal.valueOf(1000), BigDecimal.valueOf(200), false, false, true,
                UsageDataSource.API);

        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(usage);
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenAnswer(inv -> {
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return Optional.of(new CopilotBillingInfo(2, "business"));
                });
        when(apiRepository.findCopilotSeatAssignmentDate(TEST_ORG, "octocat"))
                .thenReturn(Optional.of(ym.atDay(1)));

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), false);

        assertThat(result.getIncludedCredits()).isNull();
        assertThat(result.isIncludedCreditsUnavailable()).isFalse();
        assertThat(result.getTotalGrossQuantity()).isEqualTo(100);
        assertThat(result.getUserBudgetCapacityCredits()).isEqualByComparingTo("1000");
        assertThat(result.getCoverageEndDate()).isEqualTo(cutoff);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);
    }

    @Test
    void findUsage_preservesCoverageEndDateWhenAddingIncludedCredits() {
        service.clock = Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        LocalDate cutoff = LocalDate.of(2026, 12, 3);
        MonthlyUsageReport usage = new MonthlyUsageReport(
                TEST_ORG, "octocat", ym, buildReport("octocat", ym).getDailyUsages(),
                Instant.parse("2026-12-04T00:00:00Z"), cutoff,
                null, false, null, null, false, false, false, UsageDataSource.API);

        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym)).thenReturn(usage);
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDate(TEST_ORG, "octocat"))
                .thenReturn(Optional.of(ym.atDay(1)));

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), false);

        assertThat(result.getCoverageEndDate()).isEqualTo(cutoff);
        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);
    }

    @Test
    void findUsage_dropsUnavailableBillingFlagWhenUtcMonthChangesBeforeCompletion() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T23:59:59Z"));
        service.clock = mutableUtcClock(nowRef);
        YearMonth ym = YearMonth.of(2026, 12);

        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(buildReport("octocat", ym));
        when(apiRepository.findCopilotBillingInfoForPerUser(TEST_ORG))
                .thenAnswer(inv -> {
                    nowRef.set(Instant.parse("2027-01-01T00:00:00Z"));
                    return Optional.empty();
                });

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), false);

        assertThat(result.getIncludedCredits()).isNull();
        assertThat(result.isIncludedCreditsUnavailable()).isFalse();
    }

    @Test
    void findUsage_concurrentCurrentMonthQueriesDoNotStarveWithSeparateFiniteExecutors() throws Exception {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);
        YearMonth ym = YearMonth.of(2026, 12);
        GitHubBillingClient billingClient = mock(GitHubBillingClient.class);

        when(billingClient.getAiCreditUsage(eq(TEST_ORG), eq(2026), eq(12), anyInt(), anyString()))
                .thenAnswer(inv -> {
                    UsageItemDto item = new UsageItemDto();
                    item.setProduct("Copilot");
                    item.setSku("AI Credits");
                    item.setModel("gpt-4o");
                    item.setUnitType("credits");
                    item.setGrossQuantity(10.0);
                    item.setNetQuantity(10.0);
                    AiCreditUsageResponse response = new AiCreditUsageResponse();
                    response.setUsageItems(List.of(item));
                    return response;
                });

        when(billingClient.getBudgets(eq(TEST_ORG), eq(100), eq(1), eq("user"), anyString()))
                .thenAnswer(inv -> {
                    String login = inv.getArgument(4);
                    BudgetDto budget = new BudgetDto();
                    budget.setId("budget-" + login);
                    budget.setBudgetScope("user");
                    budget.setUser(login);
                    budget.setBudgetType("BundlePricing");
                    budget.setBudgetProductSku("ai_credits");
                    budget.setBudgetAmount(10.0);
                    budget.setConsumedAmount(1.0);
                    BudgetsResponse response = new BudgetsResponse();
                    response.setBudgets(List.of(budget));
                    response.setHasNextPage(false);
                    return response;
                });

        when(billingClient.getCopilotBilling(TEST_ORG))
                .thenAnswer(inv -> {
                    SeatBreakdownDto breakdown = new SeatBreakdownDto();
                    breakdown.setTotal(2);
                    CopilotBillingResponse response = new CopilotBillingResponse();
                    response.setPlanType("business");
                    response.setSeatBreakdown(breakdown);
                    return response;
                });

        when(billingClient.getCopilotSeat(eq(TEST_ORG), anyString()))
                .thenAnswer(inv -> {
                    CopilotSeatDto seat = new CopilotSeatDto();
                    seat.setCreatedAt("2026-01-01T00:00:00Z");
                    return seat;
                });

        ExecutorService coordinatorExecutor = Executors.newFixedThreadPool(2);
        ExecutorService leafExecutor = Executors.newFixedThreadPool(2);
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            GitHubApiUsageRepository realRepo = new GitHubApiUsageRepository();
            setField(realRepo, "billingClient", billingClient);
            setField(realRepo, "self", realRepo);
            setField(realRepo, "executorServiceOverride", leafExecutor);
            setField(realRepo, "clock", fixedClock);
            invokeMethod(realRepo, "initConcurrency");

            CopilotUsageService isolatedService = new CopilotUsageService();
            isolatedService.apiRepository = realRepo;
            isolatedService.org = TEST_ORG;
            isolatedService.executorServiceOverride = coordinatorExecutor;
            isolatedService.clock = fixedClock;

            int queryCount = 4;
            CountDownLatch ready = new CountDownLatch(queryCount);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<MonthlyUsageReport>> futures = new ArrayList<>(queryCount);
            for (int i = 0; i < queryCount; i++) {
                String login = "user-" + i;
                futures.add(callers.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for concurrent callers");
                    }
                    return isolatedService.findUsage(login, ym.toString(), false);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (int i = 0; i < queryCount; i++) {
                MonthlyUsageReport report = futures.get(i).get(5, TimeUnit.SECONDS);
                assertThat(report.getLogin()).isEqualTo("user-" + i);
                assertThat(report.getDailyUsages()).hasSize(3);
                assertThat(report.getTotalGrossQuantity()).isEqualTo(30.0);
                assertThat(report.getUserBudgetCapacityCredits()).isEqualByComparingTo("1000");
                assertThat(report.getIncludedCredits()).isEqualByComparingTo(
                        PoolCapacityCalculator.calculatePoolCapacity("business", 1, ym));
            }
        } finally {
            callers.shutdownNow();
            coordinatorExecutor.shutdownNow();
            leafExecutor.shutdownNow();
        }
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void invokeMethod(Object target, String methodName) throws Exception {
        Method method = target.getClass().getDeclaredMethod(methodName);
        method.setAccessible(true);
        method.invoke(target);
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

    private static OrgCreditPoolOverview emptyOverview(YearMonth ym) {
        return new OrgCreditPoolOverview(TEST_ORG, ym, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, null, null, false, Instant.EPOCH,
                UsageDataSource.API);
    }

    private static MonthlyUsageReport buildReport(String login, YearMonth ym) {
        return buildReport(login, ym, UsageDataSource.API);
    }

    private static MonthlyUsageReport buildReport(String login, YearMonth ym, UsageDataSource dataSource) {
        UsageItem item = new UsageItem("Copilot", "AI Credits", "gpt-4o",
                "credits", 100, 0, 100, 1.0);
        DailyUsage day = new DailyUsage(ym.atDay(1), List.of(item));
        return new MonthlyUsageReport(TEST_ORG, login, ym, List.of(day), Instant.now(),
                ym.atEndOfMonth(),
                null, false, null, null, false, false, false, dataSource);
    }

    private static MonthlyUsageReport buildOrgDailyReport(YearMonth ym) {
        return buildOrgDailyReport(ym, UsageDataSource.API);
    }

    private static MonthlyUsageReport buildOrgDailyReport(YearMonth ym, UsageDataSource dataSource) {
        UsageItem firstModel = new UsageItem("Copilot", "AI Credits", "gpt-4o",
                "credits", 70, 0, 70, 0.7);
        UsageItem secondModel = new UsageItem("Copilot", "AI Credits", "gpt-4.1",
                "credits", 30, 0, 30, 0.3);
        DailyUsage firstDay = new DailyUsage(ym.atDay(1), List.of(firstModel, secondModel));
        DailyUsage secondDay = new DailyUsage(ym.atDay(2), List.of(firstModel));
        return new MonthlyUsageReport(TEST_ORG, "", ym, List.of(firstDay, secondDay), Instant.now(),
                ym.atEndOfMonth(), null, false, null, null, false, false, false, dataSource);
    }
}
