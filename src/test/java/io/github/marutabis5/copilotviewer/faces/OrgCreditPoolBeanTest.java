package io.github.marutabis5.copilotviewer.faces;

import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import io.github.marutabis5.copilotviewer.service.CopilotUsageService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OrgCreditPoolBeanTest {

    private static final LocalDate TODAY_UTC = LocalDate.of(2026, 8, 15);
    private static final YearMonth CURRENT_MONTH = YearMonth.from(TODAY_UTC);

    @Test
    void missingMonth_defaultsToCurrentMonthAndExposesCapacity() {
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH))
                .thenReturn(pageData(overview(CURRENT_MONTH, BigDecimal.TEN), emptyReport(CURRENT_MONTH)));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.getYearMonth()).isEqualTo(CURRENT_MONTH);
        assertThat(bean.isCapacityAvailable()).isTrue();
    }

    @Test
    void pastMonth_hidesCapacity() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(pastMonth))
                .thenReturn(pageData(overview(pastMonth, null), emptyReport(pastMonth)));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();

        assertThat(bean.getCreditPool()).isNotNull();
        assertThat(bean.isCapacityAvailable()).isFalse();
        assertThat(bean.isNoData()).isFalse();
    }

    @Test
    void currentMonth_with_unavailable_capacity_does_not_report_noData() {
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH))
                .thenReturn(pageData(overview(CURRENT_MONTH, null), emptyReport(CURRENT_MONTH)));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.isCapacityAvailable()).isFalse();
        assertThat(bean.isNoData()).isFalse();
    }

    @Test
    void currentMonth_with_zero_capacity_and_no_budget_is_noData() {
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH))
                .thenReturn(pageData(overview(CURRENT_MONTH, BigDecimal.ZERO), emptyReport(CURRENT_MONTH)));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.isCapacityAvailable()).isTrue();
        assertThat(bean.isNoData()).isTrue();
    }

    @Test
    void currentMonth_with_additional_budget_is_not_treated_as_noData() {
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH))
                .thenReturn(pageData(
                        overview(CURRENT_MONTH, BigDecimal.ZERO, new BigDecimal("10"), false),
                        emptyReport(CURRENT_MONTH)));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.isNoData()).isFalse();
    }

    @Test
    void chartControls_defaultAndNormalizeInvalidValues() {
        OrgCreditPoolBean bean = beanWithFixedToday();

        assertThat(bean.getChartSeries()).isEqualTo("org-wide");
        assertThat(bean.getChartMode()).isEqualTo("per-day");
        assertThat(bean.getUsageChartJson()).isEmpty();

        bean.setChartSeries("model");
        bean.setChartMode("cumulative");
        assertThat(bean.getChartSeries()).isEqualTo("model");
        assertThat(bean.getChartMode()).isEqualTo("cumulative");

        bean.setChartSeries("invalid");
        bean.setChartMode(null);
        assertThat(bean.getChartSeries()).isEqualTo("org-wide");
        assertThat(bean.getChartMode()).isEqualTo("per-day");
    }

    @Test
    void usageChartJson_usesUtcCutoffAndSwitchesSeriesAndMode() {
        LocalDate shortToday = LocalDate.of(2026, 8, 3);
        YearMonth month = YearMonth.from(shortToday);
        DailyUsage day1 = new DailyUsage(month.atDay(1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 12, 0, 12, 1.2),
                new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 3, 0, 3, 0.3)));
        MonthlyUsageReport dailyReport = new MonthlyUsageReport(
                "test-org", "", month, List.of(day1), Instant.EPOCH);

        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(month))
                .thenReturn(pageData(overview(month, BigDecimal.TEN), dailyReport));

        OrgCreditPoolBean bean = beanWithFixedToday(shortToday);
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.getUsageChartJson())
                .contains("\"labels\":[\"2026-08-01\",\"2026-08-02\",\"2026-08-03\"]")
                .contains("\"label\":\"test-org\"")
                .contains("\"data\":[15.0,0.0,0.0]")
                .contains("\"stacked\":false");

        bean.setChartSeries("model");
        bean.setChartMode("cumulative");
        assertThat(bean.getUsageChartJson())
                .contains("\"label\":\"gpt-4.1\"")
                .contains("\"data\":[3.0,3.0,3.0]")
                .contains("\"label\":\"gpt-4o\"")
                .contains("\"data\":[12.0,12.0,12.0]")
                .contains("\"stacked\":true");
    }

    @Test
    void usageChartJson_emptyDailyUsageStillProducesValidJson() {
        LocalDate shortToday = LocalDate.of(2026, 8, 3);
        YearMonth month = YearMonth.from(shortToday);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(month))
                .thenReturn(pageData(overview(month, BigDecimal.TEN), emptyReport(month)));

        OrgCreditPoolBean bean = beanWithFixedToday(shortToday);
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.getUsageChartJson())
                .contains("\"labels\":[\"2026-08-01\",\"2026-08-02\",\"2026-08-03\"]")
                .contains("\"data\":[0.0,0.0,0.0]");

        bean.setChartSeries("model");
        assertThat(bean.getUsageChartJson())
                .contains("\"type\":\"line\"")
                .contains("\"labels\":[\"2026-08-01\",\"2026-08-02\",\"2026-08-03\"]")
                .doesNotContain("\"datasets\":");
    }

    private static CopilotUsageService.OrgCreditPoolPageData pageData(
            OrgCreditPoolOverview overview, MonthlyUsageReport dailyReport) {
        return new CopilotUsageService.OrgCreditPoolPageData(overview, dailyReport);
    }

    private static MonthlyUsageReport emptyReport(YearMonth yearMonth) {
        return new MonthlyUsageReport("test-org", "", yearMonth, List.of(), Instant.EPOCH);
    }

    private static OrgCreditPoolOverview overview(YearMonth yearMonth, BigDecimal capacity) {
        return overview(yearMonth, capacity, null, false);
    }

    private static OrgCreditPoolOverview overview(YearMonth yearMonth, BigDecimal capacity,
                                                  BigDecimal additionalBudget,
                                                  boolean preventFurtherUsage) {
        return new OrgCreditPoolOverview(
                "test-org",
                yearMonth,
                BigDecimal.TEN,
                BigDecimal.ONE,
                BigDecimal.TEN,
                BigDecimal.ZERO,
                capacity,
                additionalBudget,
                preventFurtherUsage,
                Instant.EPOCH);
    }

    private static OrgCreditPoolBean beanWithFixedToday() {
        return beanWithFixedToday(TODAY_UTC);
    }

    private static OrgCreditPoolBean beanWithFixedToday(LocalDate fixedToday) {
        return new OrgCreditPoolBean() {
            @Override
            LocalDate todayUtc() {
                return fixedToday;
            }
        };
    }
}
