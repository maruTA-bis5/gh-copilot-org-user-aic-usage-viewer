package io.github.marutabis5.copilotviewer.domain.model;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrgCreditPoolOverviewTest {

    @Test
    void unavailable_pool_capacity_keeps_derived_values_unavailable() {
        OrgCreditPoolOverview overview = new OrgCreditPoolOverview(
                "org",
                YearMonth.of(2026, 9),
                BigDecimal.valueOf(30),
                BigDecimal.valueOf(20),
                BigDecimal.valueOf(8),
                BigDecimal.valueOf(14),
                null,
                BigDecimal.valueOf(10),
                false,
                Instant.EPOCH,
                UsageDataSource.API);

        assertThat(overview.isPoolCapacityAvailable()).isFalse();
        assertThat(overview.getTotalPoolCapacity()).isNull();
        assertThat(overview.getRemainingPool()).isNull();
        assertThat(overview.getUsageRatePercent()).isNull();
        assertThat(overview.getTotalDiscountQuantity()).isEqualByComparingTo("20");
        assertThat(overview.getAdditionalCreditsUsedWithinBudget()).isEqualByComparingTo("8");
        assertThat(overview.getRemainingAdditionalCredits()).isEqualByComparingTo("2");
        assertThat(overview.getAdditionalBudgetUsageRatePercent()).isEqualByComparingTo("80");
    }

    @Test
    void zero_pool_capacity_is_still_available() {
        OrgCreditPoolOverview overview = new OrgCreditPoolOverview(
                "org", YearMonth.of(2026, 9), BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, false,
                Instant.EPOCH, UsageDataSource.API);

        assertThat(overview.isPoolCapacityAvailable()).isTrue();
        assertThat(overview.getTotalPoolCapacity()).isZero();
        assertThat(overview.getRemainingPool()).isZero();
        assertThat(overview.getUsageRatePercent()).isZero();
    }

    @Test
    void derives_additional_budget_values_from_credit_quantity() {
        OrgCreditPoolOverview overview = new OrgCreditPoolOverview(
                "org",
                YearMonth.of(2026, 9),
                BigDecimal.valueOf(30),
                BigDecimal.valueOf(20),
                BigDecimal.valueOf(8),
                BigDecimal.valueOf(14),
                BigDecimal.valueOf(100),
                BigDecimal.valueOf(10),
                false,
                Instant.EPOCH,
                UsageDataSource.API);

        assertThat(overview.isAdditionalBudgetSet()).isTrue();
        assertThat(overview.getAdditionalCreditsUsedWithinBudget()).isEqualByComparingTo("8");
        assertThat(overview.getRemainingAdditionalCredits()).isEqualByComparingTo("2");
        assertThat(overview.getCreditBudgetOverage()).isEqualByComparingTo("0");
        assertThat(overview.getAdditionalBudgetUsageRatePercent()).isEqualByComparingTo("80");
        assertThat(overview.isCreditBudgetOverageVisible()).isTrue();
    }

    @Test
    void hides_budget_details_when_budget_is_not_set() {
        OrgCreditPoolOverview overview = new OrgCreditPoolOverview(
                "org",
                YearMonth.of(2026, 9),
                BigDecimal.valueOf(30),
                BigDecimal.valueOf(20),
                BigDecimal.valueOf(12),
                BigDecimal.valueOf(6),
                BigDecimal.valueOf(100),
                null,
                false,
                Instant.EPOCH,
                UsageDataSource.API);

        assertThat(overview.isAdditionalBudgetSet()).isFalse();
        assertThat(overview.getAdditionalCreditsUsedWithinBudget()).isEqualByComparingTo("0");
        assertThat(overview.getAdditionalBudgetUsageRatePercent()).isEqualByComparingTo("0");
        assertThat(overview.getRemainingAdditionalCredits()).isEqualByComparingTo("0");
        assertThat(overview.getCreditBudgetOverage()).isEqualByComparingTo("0");
        assertThat(overview.isCreditBudgetOverageVisible()).isFalse();
    }

    @Test
    void derives_budget_overage_from_total_net_quantity() {
        OrgCreditPoolOverview overview = new OrgCreditPoolOverview(
                "org",
                YearMonth.of(2026, 9),
                BigDecimal.valueOf(30),
                BigDecimal.valueOf(20),
                BigDecimal.valueOf(14),
                BigDecimal.valueOf(4),
                BigDecimal.valueOf(100),
                BigDecimal.valueOf(10),
                false,
                Instant.EPOCH,
                UsageDataSource.API);

        assertThat(overview.getAdditionalCreditsUsedWithinBudget()).isEqualByComparingTo("10");
        assertThat(overview.getRemainingAdditionalCredits()).isEqualByComparingTo("0");
        assertThat(overview.getCreditBudgetOverage()).isEqualByComparingTo("4");
        assertThat(overview.getAdditionalBudgetUsageRatePercent()).isEqualByComparingTo("100");
        assertThat(overview.isCreditBudgetOverageVisible()).isTrue();
    }

    @Test
    void hides_budget_overage_when_further_usage_is_prevented() {
        OrgCreditPoolOverview overview = new OrgCreditPoolOverview(
                "org",
                YearMonth.of(2026, 9),
                BigDecimal.valueOf(30),
                BigDecimal.valueOf(20),
                BigDecimal.valueOf(14),
                BigDecimal.valueOf(4),
                BigDecimal.valueOf(100),
                BigDecimal.valueOf(10),
                true,
                Instant.EPOCH,
                UsageDataSource.API);

        assertThat(overview.getCreditBudgetOverage()).isEqualByComparingTo("4");
        assertThat(overview.isCreditBudgetOverageVisible()).isFalse();
    }

    @Test
    void dataSourceParticipatesInEquality() {
        OrgCreditPoolOverview apiOverview = new OrgCreditPoolOverview(
                "org", YearMonth.of(2026, 9), BigDecimal.TEN, BigDecimal.ONE,
                BigDecimal.TEN, BigDecimal.ZERO, null, null, false, Instant.EPOCH,
                UsageDataSource.API);
        OrgCreditPoolOverview dbOverview = new OrgCreditPoolOverview(
                "org", YearMonth.of(2026, 9), BigDecimal.TEN, BigDecimal.ONE,
                BigDecimal.TEN, BigDecimal.ZERO, null, null, false, Instant.EPOCH,
                UsageDataSource.DATABASE);

        assertThat(apiOverview.getDataSource()).isEqualTo(UsageDataSource.API);
        assertThat(dbOverview.getDataSource()).isEqualTo(UsageDataSource.DATABASE);
        assertThat(dbOverview).isNotEqualTo(apiOverview);
        assertThat(dbOverview.toString()).contains("dataSource=DATABASE");
    }

    @Test
    void nullDataSourceIsRejected() {
        assertThatThrownBy(() -> new OrgCreditPoolOverview(
                "org", YearMonth.of(2026, 9), BigDecimal.TEN, BigDecimal.ONE,
                BigDecimal.TEN, BigDecimal.ZERO, null, null, false, Instant.EPOCH, null))
                .isInstanceOf(NullPointerException.class);
    }
}
