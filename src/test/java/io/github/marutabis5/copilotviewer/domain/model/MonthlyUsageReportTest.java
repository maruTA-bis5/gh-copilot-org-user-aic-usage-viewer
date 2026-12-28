package io.github.marutabis5.copilotviewer.domain.model;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MonthlyUsageReportTest {

    @Test
    void unavailableAllocationIsDistinctFromAnUncalculatedAllocation() {
        YearMonth month = YearMonth.of(2026, 11);
        MonthlyUsageReport uncalculated = report(month, List.of(), null, false, null, null, false, false, false, UsageDataSource.API);
        MonthlyUsageReport unavailable = report(month, List.of(), null, true, null, null, false, false, false, UsageDataSource.API);

        assertThat(uncalculated.isIncludedCreditsUnavailable()).isFalse();
        assertThat(unavailable.isIncludedCreditsUnavailable()).isTrue();
        assertThat(unavailable).isNotEqualTo(uncalculated);
    }

    @Test
    void unavailableAllocationCannotHaveACreditValue() {
        assertThatThrownBy(() -> report(
                YearMonth.of(2026, 11), List.of(), BigDecimal.ZERO, true,
                null, null, false, false, false, UsageDataSource.API))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void userBudgetMetricsCountIncludedGrossCreditsAndCapAtTheBudget() {
        YearMonth month = YearMonth.of(2026, 11);
        DailyUsage day = new DailyUsage(month.atDay(1), List.of(
                new UsageItem("Copilot", "AI Credits", "model", "credits",
                        20, 0, 12, 1)));

        MonthlyUsageReport report = report(
                month, List.of(day), null, false,
                BigDecimal.valueOf(25), null, false, false, false, UsageDataSource.API);

        assertThat(report.isUserBudgetSet()).isTrue();
        assertThat(report.getUserBudgetCapacityCredits()).isEqualByComparingTo("25");
        assertThat(report.getRemainingUserBudgetCredits()).isEqualByComparingTo("5");
        assertThat(report.getUserBudgetUsageRatePercent()).isEqualByComparingTo("80");
        assertThat(report.isUserBudgetBlocked()).isFalse();
    }

    @Test
    void zeroCapacityBudgetIsExplicitlyBlockedAndShowsFullyUsedProgress() {
        MonthlyUsageReport report = report(
                YearMonth.of(2026, 11), List.of(), null, false,
                BigDecimal.ZERO, null, false, false, true, UsageDataSource.API);

        assertThat(report.getRemainingUserBudgetCredits()).isZero();
        assertThat(report.getUserBudgetUsageRatePercent()).isEqualByComparingTo("100");
        assertThat(report.isUserBudgetBlocked()).isTrue();
    }

    @Test
    void exhaustedBudgetDoesNotBlockWhenFurtherUsageIsAllowed() {
        MonthlyUsageReport report = report(
                YearMonth.of(2026, 11), List.of(), null, false,
                BigDecimal.TEN, BigDecimal.TEN, false, false, false, UsageDataSource.API);

        assertThat(report.getUserBudgetUsageRatePercent()).isEqualByComparingTo("100");
        assertThat(report.isUserBudgetBlocked()).isFalse();
    }

    @Test
    void userBudgetMetricsAreUnavailableWhenNoBudgetIsSet() {
        MonthlyUsageReport report = report(
                YearMonth.of(2026, 11), List.of(), null, false,
                null, null, false, false, false, UsageDataSource.API);

        assertThat(report.isUserBudgetSet()).isFalse();
        assertThat(report.getUserBudgetCapacityCredits()).isNull();
        assertThat(report.getRemainingUserBudgetCredits()).isNull();
        assertThat(report.getUserBudgetUsageRatePercent()).isNull();
    }

    @Test
    void universalBudgetUsesApiReportedPerUserConsumption() {
        MonthlyUsageReport report = report(
                YearMonth.of(2026, 11), List.of(), null, false,
                BigDecimal.valueOf(1000), BigDecimal.valueOf(450), true, false, true, UsageDataSource.API);

        assertThat(report.isUniversalBudget()).isTrue();
        assertThat(report.getRemainingUserBudgetCredits()).isEqualByComparingTo("550");
        assertThat(report.getUserBudgetUsageRatePercent()).isEqualByComparingTo("45");
        assertThat(report.isUserBudgetBlocked()).isFalse();
    }

    @Test
    void unavailableBudgetLookupIsDistinctFromNoBudget() {
        MonthlyUsageReport unavailable = report(
                YearMonth.of(2026, 11), List.of(), null, false,
                null, null, false, true, false, UsageDataSource.API);

        assertThat(unavailable.isUserBudgetLookupUnavailable()).isTrue();
        assertThat(unavailable.isUserBudgetSet()).isFalse();
    }

    @Test
    void dataSourceParticipatesInEquality() {
        YearMonth month = YearMonth.of(2026, 11);
        MonthlyUsageReport apiReport = report(
                month, List.of(), null, false, null, null, false, false, false, UsageDataSource.API);
        MonthlyUsageReport dbReport = report(
                month, List.of(), null, false, null, null, false, false, false, UsageDataSource.DATABASE);

        assertThat(apiReport.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(dbReport.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(dbReport).isNotEqualTo(apiReport);
        assertThat(dbReport.toString()).contains("dataSource=DATABASE");
    }

    @Test
    void nullDataSourceIsRejected() {
        assertThatThrownBy(() -> report(
                YearMonth.of(2026, 11), List.of(), null, false,
                null, null, false, false, false, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void coverageEndDate_isRequiredAndParticipatesInEquality() {
        YearMonth dec2026 = YearMonth.of(2026, 12);
        Instant fetchedJan1 = Instant.parse("2027-01-01T00:00:00Z");

        MonthlyUsageReport fullMonth = new MonthlyUsageReport(
                "org", "alice", dec2026, List.of(), fetchedJan1,
                dec2026.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.API);
        MonthlyUsageReport explicitCutoff = new MonthlyUsageReport(
                "org", "alice", dec2026, List.of(), fetchedJan1,
                LocalDate.of(2026, 12, 3),
                null, false, null, null, false, false, false, UsageDataSource.API);

        assertThat(fullMonth.getCoverageEndDate()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(explicitCutoff.getCoverageEndDate()).isEqualTo(LocalDate.of(2026, 12, 3));
        assertThat(explicitCutoff).isNotEqualTo(fullMonth);
        assertThatThrownBy(() -> new MonthlyUsageReport(
                "org", "alice", dec2026, List.of(), fetchedJan1,
                null,
                null, false, null, null, false, false, false, UsageDataSource.API))
                .isInstanceOf(NullPointerException.class);
    }

    private static MonthlyUsageReport report(YearMonth month,
                                             List<DailyUsage> dailyUsages,
                                             BigDecimal includedCredits,
                                             boolean includedCreditsUnavailable,
                                             BigDecimal userBudgetCapacityCredits,
                                             BigDecimal userBudgetConsumedCredits,
                                             boolean universalBudget,
                                             boolean userBudgetLookupUnavailable,
                                             boolean preventFurtherUserBudgetUsage,
                                             UsageDataSource dataSource) {
        return new MonthlyUsageReport(
                "org", "alice", month, dailyUsages, Instant.EPOCH,
                month.atEndOfMonth(),
                includedCredits, includedCreditsUnavailable,
                userBudgetCapacityCredits, userBudgetConsumedCredits,
                universalBudget, userBudgetLookupUnavailable, preventFurtherUserBudgetUsage,
                dataSource);
    }
}
