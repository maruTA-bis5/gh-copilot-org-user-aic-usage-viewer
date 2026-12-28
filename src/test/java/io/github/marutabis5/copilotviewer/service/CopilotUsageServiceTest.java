package io.github.marutabis5.copilotviewer.service;

import io.github.marutabis5.copilotviewer.domain.model.CopilotBillingInfo;
import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.infrastructure.database.DatabaseUsageRepository;
import io.github.marutabis5.copilotviewer.infrastructure.github.GitHubApiUsageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;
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
                TEST_ORG, "octocat", ym, List.of(), Instant.now(),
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
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym)).thenThrow(failure);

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
        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenReturn(Optional.empty());

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), true);

        assertThat(result.getDataSource()).isEqualTo(UsageDataSource.API);
        verify(apiRepository).findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym);
        verifyNoInteractions(databaseRepository);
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
                        TEST_ORG, "new-user", ym, List.of(), Instant.EPOCH,
                        null, false, null, null, false, false, false, UsageDataSource.API));
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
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
                TEST_ORG, "octocat", ym, List.of(), Instant.EPOCH,
                null, false, BigDecimal.valueOf(1000), BigDecimal.valueOf(250), true, false, true,
                UsageDataSource.API);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(report);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenReturn(Optional.empty());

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
                TEST_ORG, "octocat", ym, List.of(), Instant.EPOCH,
                null, false, null, null, false, true, false, UsageDataSource.API);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(report);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenReturn(Optional.empty());

        MonthlyUsageReport result = service.findUsage("octocat", ym.toString(), false);

        assertThat(result.isUserBudgetLookupUnavailable()).isTrue();
        assertThat(result.isUserBudgetSet()).isFalse();
    }

    @Test
    void findUsage_existingUserReceivesFullAllocation() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "existing", ym))
                .thenReturn(buildReport("existing", ym));
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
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
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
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
        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenReturn(Optional.empty());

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
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(buildReport("octocat", ym));
        GitHubApiException failure = new GitHubApiException(status, "Billing API failed");
        when(apiRepository.findCopilotBillingInfo(TEST_ORG)).thenThrow(failure);

        assertThatThrownBy(() -> service.findUsage("octocat", ym.toString(), false)).isSameAs(failure);
        verify(apiRepository, never()).findCopilotSeatAssignmentDate(anyString(), anyString());
    }

    @Test
    void findUsage_propagatesUnrecognizedPlanType() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(buildReport("octocat", ym));
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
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
    void findUsage_rechecksUtcMonthBeforeAttachingSeatIncludedCredits() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        AtomicReference<YearMonth> clockMonth = new AtomicReference<>(ym);
        CopilotUsageService rolloverService = serviceWithClock(clockMonth);
        MonthlyUsageReport apiReport = buildReport("octocat", ym, UsageDataSource.API);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenAnswer(inv -> {
                    // Simulate UTC month rolling over while usage fetch is in flight
                    clockMonth.set(ym.plusMonths(1));
                    return apiReport;
                });

        MonthlyUsageReport result = rolloverService.findUsage("octocat", ym.toString(), false);

        assertThat(result.getIncludedCredits()).isNull();
        assertThat(result.isIncludedCreditsUnavailable()).isFalse();
        verify(apiRepository, never()).findCopilotBillingInfo(anyString());
        verify(apiRepository, never()).findCopilotSeatAssignmentDate(anyString(), anyString());
    }

    @Test
    void getOrgCreditPoolOverview_rechecksUtcMonthBeforeComputingPoolCapacity() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        AtomicReference<YearMonth> clockMonth = new AtomicReference<>(ym);
        CopilotUsageService rolloverService = serviceWithClock(clockMonth);
        OrgCreditPoolOverview rawOverview = emptyOverview(ym);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenAnswer(inv -> {
                    // Simulate UTC month rolling over during billing lookup
                    clockMonth.set(ym.plusMonths(1));
                    return Optional.of(new CopilotBillingInfo(2, "business"));
                });
        when(databaseRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenReturn(rawOverview);

        OrgCreditPoolOverview result = rolloverService.getOrgCreditPoolOverview(ym, false);

        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getTotalPoolCapacity()).isNull();
        assertThat(result.getRemainingPool()).isNull();
        assertThat(result.getUsageRatePercent()).isNull();
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
    }

    @Test
    void getOrgCreditPoolOverview_rolloverDuringBillingWithForceRefreshRefreshesAndSaves() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        AtomicReference<YearMonth> clockMonth = new AtomicReference<>(ym);
        CopilotUsageService rolloverService = serviceWithClock(clockMonth);
        OrgCreditPoolOverview rawApi = emptyOverview(ym);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenAnswer(inv -> {
                    // Simulate UTC month rolling over during billing lookup
                    clockMonth.set(ym.plusMonths(1));
                    return Optional.of(new CopilotBillingInfo(2, "business"));
                });
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym)).thenReturn(rawApi);
        when(databaseRepository.save(rawApi)).thenReturn(rawApi);

        OrgCreditPoolOverview result = rolloverService.getOrgCreditPoolOverview(ym, true);

        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getTotalPoolCapacity()).isNull();
        verify(apiRepository, never()).findCopilotSeatAssignmentDates(anyString());
        verify(apiRepository).findOrgCreditPoolUsage(TEST_ORG, ym);
        verify(databaseRepository).save(rawApi);
    }

    @Test
    void getOrgCreditPoolOverview_rechecksUtcMonthAfterUsageFetchCompletes() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        AtomicReference<YearMonth> clockMonth = new AtomicReference<>(ym);
        CopilotUsageService rolloverService = serviceWithClock(clockMonth);
        OrgCreditPoolOverview rawApi = emptyOverview(ym);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenReturn(List.of(ym.atDay(1)));
        when(apiRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenAnswer(inv -> {
                    // Simulate UTC month rolling over while usage fetch is in flight
                    clockMonth.set(ym.plusMonths(1));
                    return rawApi;
                });

        OrgCreditPoolOverview result = rolloverService.getOrgCreditPoolOverview(ym, false);

        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getTotalPoolCapacity()).isNull();
        assertThat(result.getRemainingPool()).isNull();
        assertThat(result.getUsageRatePercent()).isNull();
        verify(apiRepository).findCopilotSeatAssignmentDates(TEST_ORG);
        verify(apiRepository).findOrgCreditPoolUsage(TEST_ORG, ym);
    }

    @Test
    void findUsage_rechecksUtcMonthAfterSeatLookupCompletes() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        AtomicReference<YearMonth> clockMonth = new AtomicReference<>(ym);
        CopilotUsageService rolloverService = serviceWithClock(clockMonth);
        MonthlyUsageReport apiReport = buildReport("octocat", ym, UsageDataSource.API);
        when(apiRepository.findByOrgAndUserAndMonth(TEST_ORG, "octocat", ym))
                .thenReturn(apiReport);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDate(TEST_ORG, "octocat"))
                .thenAnswer(inv -> {
                    // Simulate UTC month rolling over during seat assignment lookup
                    clockMonth.set(ym.plusMonths(1));
                    return Optional.of(ym.atDay(1));
                });

        MonthlyUsageReport result = rolloverService.findUsage("octocat", ym.toString(), false);

        assertThat(result.getIncludedCredits()).isNull();
        assertThat(result.isIncludedCreditsUnavailable()).isFalse();
        verify(apiRepository).findCopilotSeatAssignmentDate(TEST_ORG, "octocat");
    }

    @Test
    void getOrgCreditPoolOverview_rechecksUtcMonthAfterSeatLookupCompletes() {
        YearMonth ym = YearMonth.now(ZoneOffset.UTC);
        AtomicReference<YearMonth> clockMonth = new AtomicReference<>(ym);
        CopilotUsageService rolloverService = serviceWithClock(clockMonth);
        OrgCreditPoolOverview rawOverview = emptyOverview(ym);
        when(apiRepository.findCopilotBillingInfo(TEST_ORG))
                .thenReturn(Optional.of(new CopilotBillingInfo(2, "business")));
        when(apiRepository.findCopilotSeatAssignmentDates(TEST_ORG))
                .thenAnswer(inv -> {
                    // Simulate UTC month rolling over during seat assignments lookup
                    clockMonth.set(ym.plusMonths(1));
                    return List.of(ym.atDay(1));
                });
        when(databaseRepository.findOrgCreditPoolUsage(TEST_ORG, ym))
                .thenReturn(rawOverview);

        OrgCreditPoolOverview result = rolloverService.getOrgCreditPoolOverview(ym, false);

        assertThat(result.isPoolCapacityAvailable()).isFalse();
        assertThat(result.getTotalPoolCapacity()).isNull();
        assertThat(result.getRemainingPool()).isNull();
        assertThat(result.getUsageRatePercent()).isNull();
        verify(apiRepository).findCopilotSeatAssignmentDates(TEST_ORG);
    }

    private CopilotUsageService serviceWithClock(AtomicReference<YearMonth> clockMonth) {
        CopilotUsageService custom = new CopilotUsageService() {
            @Override
            YearMonth currentUtcMonth() {
                return clockMonth.get();
            }
        };
        custom.apiRepository = apiRepository;
        custom.databaseRepository = databaseRepository;
        custom.org = TEST_ORG;
        return custom;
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
                null, false, null, null, false, false, false, dataSource);
    }
}
