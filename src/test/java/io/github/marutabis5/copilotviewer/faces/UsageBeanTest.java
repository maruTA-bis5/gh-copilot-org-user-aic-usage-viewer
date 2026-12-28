package io.github.marutabis5.copilotviewer.faces;

import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import io.github.marutabis5.copilotviewer.service.CopilotUsageService;
import io.github.marutabis5.copilotviewer.service.GitHubApiException;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.FacesContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class UsageBeanTest {

    @Test
    void userBudgetSummaryIsCurrentMonthOnly() {
        YearMonth currentMonth = YearMonth.now(ZoneOffset.UTC);
        MonthlyUsageReport currentReport = report(currentMonth, List.of(), null, false, UsageDataSource.API);
        MonthlyUsageReport pastReport = report(currentMonth.minusMonths(1), List.of(), null, false, UsageDataSource.API);

        assertThat(beanWithReport(currentReport, currentMonth, mock(FacesContext.class)).isCurrentMonth()).isTrue();
        assertThat(beanWithReport(pastReport, currentMonth, mock(FacesContext.class)).isCurrentMonth()).isFalse();
    }

    @Test
    void allocationIsVisibleBeforeFirstUsage() {
        UsageBean bean = beanWithAllocation(BigDecimal.valueOf(1836));

        assertThat(bean.isHasData()).isTrue();
        assertThat(bean.isNoData()).isTrue();
        assertThat(bean.getReport().getIncludedCredits()).isEqualByComparingTo("1836");
    }

    @Test
    void emptyHistoricalReportStillShowsOnlyNoDataMessage() {
        UsageBean bean = beanWithAllocation(null);

        assertThat(bean.isHasData()).isFalse();
        assertThat(bean.isNoData()).isTrue();
    }

    @Test
    void unavailableAllocationPreservesUsageAndDisplaysWarning() {
        YearMonth month = YearMonth.of(2026, 11);
        UsageItem item = new UsageItem("Copilot", "AI Credits", "gpt-4o",
                "credits", 100, 0, 100, 1.0);
        MonthlyUsageReport report = report(month,
                List.of(new DailyUsage(month.atDay(1), List.of(item))), null, true, UsageDataSource.API);
        FacesContext facesContext = mock(FacesContext.class);

        UsageBean bean = beanWithReport(report, facesContext);

        assertThat(bean.getReport()).isSameAs(report);
        assertThat(bean.getReport().getTotalGrossQuantity()).isEqualTo(100);
        assertThat(bean.getReport().isIncludedCreditsUnavailable()).isTrue();
        assertThat(bean.isHasData()).isTrue();
        assertThat(bean.isNoData()).isFalse();
        ArgumentCaptor<FacesMessage> message = ArgumentCaptor.forClass(FacesMessage.class);
        verify(facesContext).addMessage(isNull(), message.capture());
        assertThat(message.getValue().getSeverity()).isEqualTo(FacesMessage.SEVERITY_WARN);
        assertThat(message.getValue().getSummary()).contains("Seat included credits unavailable");
        assertThat(message.getValue().getDetail()).contains("subscription", "permissions");
    }

    @Test
    void unavailableAllocationIsVisibleBeforeFirstUsage() {
        YearMonth month = YearMonth.of(2026, 11);
        MonthlyUsageReport report = report(month, List.of(), null, true, UsageDataSource.API);

        UsageBean bean = beanWithReport(report, mock(FacesContext.class));

        assertThat(bean.isHasData()).isTrue();
        assertThat(bean.isNoData()).isTrue();
        assertThat(bean.getReport().isIncludedCreditsUnavailable()).isTrue();
    }

    @Test
    void dataSourceDisplayAndCanRefetchReflectProvenanceAndMonth() {
        YearMonth currentMonth = YearMonth.of(2026, 8);
        YearMonth pastMonth = currentMonth.minusMonths(1);

        UsageBean emptyBean = beanWithFixedCurrentMonth(currentMonth);
        assertThat(emptyBean.getDataSourceDisplay()).isEmpty();
        assertThat(emptyBean.isCanRefetch()).isFalse();

        MonthlyUsageReport pastDb = report(pastMonth, List.of(), null, false, UsageDataSource.DATABASE);
        UsageBean pastDbBean = beanWithReport(pastDb, currentMonth, mock(FacesContext.class));
        assertThat(pastDbBean.getDataSourceDisplay()).isEqualTo("Database");
        assertThat(pastDbBean.isCanRefetch()).isTrue();

        MonthlyUsageReport pastApi = report(pastMonth, List.of(), null, false, UsageDataSource.API);
        UsageBean pastApiBean = beanWithReport(pastApi, currentMonth, mock(FacesContext.class));
        assertThat(pastApiBean.getDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(pastApiBean.isCanRefetch()).isFalse();

        MonthlyUsageReport currentDb = report(currentMonth, List.of(), null, false, UsageDataSource.DATABASE);
        UsageBean currentDbBean = beanWithReport(currentDb, currentMonth, mock(FacesContext.class));
        assertThat(currentDbBean.isCanRefetch()).isFalse();
    }

    @Test
    void forceRefreshUsesLoadedReportIdentityAndSwitchesSourceToApiAndRebuildsChart() {
        YearMonth currentMonth = YearMonth.of(2026, 8);
        YearMonth pastMonth = currentMonth.minusMonths(1);
        DailyUsage oldDay = new DailyUsage(pastMonth.atDay(1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 5, 0, 5, 0.5)));
        DailyUsage refreshedDay = new DailyUsage(pastMonth.atDay(2), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 12, 0, 12, 1.2)));
        MonthlyUsageReport dbReport = new MonthlyUsageReport(
                "org", "alice", pastMonth, List.of(oldDay), Instant.EPOCH,
                pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.DATABASE);
        MonthlyUsageReport refreshedReport = new MonthlyUsageReport(
                "org", "alice", pastMonth, List.of(refreshedDay), Instant.parse("2026-08-01T12:00:00Z"),
                pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.API);

        CopilotUsageService service = mock(CopilotUsageService.class);
        when(service.findUsage("alice", pastMonth.toString(), false)).thenReturn(dbReport);
        when(service.findUsage("alice", pastMonth.toString(), true)).thenReturn(refreshedReport);

        UsageBean bean = beanWithFixedCurrentMonth(currentMonth);
        bean.usageService = service;
        bean.setLogin("alice");
        bean.setYearMonth(pastMonth);

        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.restoreFromParams();
            String beforeChart = bean.getUsageChartJson();
            assertThat(beforeChart).contains("5.00");

            // Simulate user editing form fields without clicking Search
            bean.setLogin("bob");
            bean.setYearMonth(pastMonth.minusMonths(1));
            bean.forceRefresh();
        }

        assertThat(bean.getReport()).isSameAs(refreshedReport);
        assertThat(bean.getDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(bean.isCanRefetch()).isFalse();
        assertThat(bean.getUsageChartJson()).contains("12.00").doesNotContain("5.00");
        verify(service).findUsage("alice", pastMonth.toString(), true);
    }

    @Test
    void forceRefreshIsNoOpWhenNotRefetchable() {
        YearMonth currentMonth = YearMonth.of(2026, 8);
        MonthlyUsageReport apiReport = report(
                currentMonth.minusMonths(1), List.of(), null, false, UsageDataSource.API);
        CopilotUsageService service = mock(CopilotUsageService.class);
        when(service.findUsage("alice", currentMonth.minusMonths(1).toString(), false)).thenReturn(apiReport);

        UsageBean bean = beanWithFixedCurrentMonth(currentMonth);
        bean.usageService = service;
        bean.setLogin("alice");
        bean.setYearMonth(currentMonth.minusMonths(1));

        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.restoreFromParams();
            bean.forceRefresh();
        }

        verify(service).findUsage("alice", currentMonth.minusMonths(1).toString(), false);
        verifyNoMoreInteractions(service);
    }

    @Test
    void forceRefreshFailureRetainsDisplayedCachedReportAndChartAndEmitsError() {
        YearMonth currentMonth = YearMonth.of(2026, 8);
        YearMonth pastMonth = currentMonth.minusMonths(1);
        DailyUsage cachedDay = new DailyUsage(pastMonth.atDay(1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 7, 0, 7, 0.7)));
        MonthlyUsageReport dbReport = new MonthlyUsageReport(
                "org", "alice", pastMonth, List.of(cachedDay), Instant.EPOCH,
                pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.DATABASE);

        CopilotUsageService service = mock(CopilotUsageService.class);
        when(service.findUsage("alice", pastMonth.toString(), false)).thenReturn(dbReport);
        when(service.findUsage("alice", pastMonth.toString(), true))
                .thenThrow(new GitHubApiException(503, "Service unavailable"));

        UsageBean bean = beanWithFixedCurrentMonth(currentMonth);
        bean.usageService = service;
        bean.setLogin("alice");
        bean.setYearMonth(pastMonth);

        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.restoreFromParams();
            bean.forceRefresh();
        }

        assertThat(bean.getReport()).isSameAs(dbReport);
        assertThat(bean.getDataSourceDisplay()).isEqualTo("Database");
        assertThat(bean.isCanRefetch()).isTrue();
        assertThat(bean.getUsageChartJson()).contains("7.00");
        ArgumentCaptor<FacesMessage> message = ArgumentCaptor.forClass(FacesMessage.class);
        verify(facesContext).addMessage(isNull(), message.capture());
        assertThat(message.getValue().getSeverity()).isEqualTo(FacesMessage.SEVERITY_ERROR);
        assertThat(message.getValue().getSummary()).contains("503");
    }

    @Test
    void chartControls_defaultAndNormalizeInvalidValues() {
        UsageBean bean = new UsageBean();

        assertThat(bean.getChartSeries()).isEqualTo("user");
        assertThat(bean.getChartMode()).isEqualTo("per-day");
        assertThat(bean.getUsageChartJson()).isEmpty();

        bean.setChartSeries("model");
        bean.setChartMode("cumulative");
        assertThat(bean.getChartSeries()).isEqualTo("model");
        assertThat(bean.getChartMode()).isEqualTo("cumulative");

        bean.setChartSeries("unknown");
        bean.setChartMode(null);
        assertThat(bean.getChartSeries()).isEqualTo("user");
        assertThat(bean.getChartMode()).isEqualTo("per-day");
    }

    @Test
    void usageChartJson_usesReportCoverageEndDateEvenAfterUtcDateAdvances() {
        YearMonth month = YearMonth.of(2026, 12);
        LocalDate fetchedCutoff = LocalDate.of(2026, 12, 3);
        DailyUsage day1 = new DailyUsage(month.atDay(1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10, 0, 10, 1.0),
                new UsageItem("Copilot", "AI Credits", "", "credits", 2, 0, 2, 0.2)));
        MonthlyUsageReport report = new MonthlyUsageReport(
                "org", "alice", month, List.of(day1), Instant.parse("2026-12-03T23:59:59Z"),
                fetchedCutoff, null, false, null, null, false, false, false, UsageDataSource.API);

        // Simulate toggling after UTC midnight rollover to Dec 4.
        UsageBean bean = beanWithReportAndToday(report, LocalDate.of(2026, 12, 4), mock(FacesContext.class));

        String userPerDay = bean.getUsageChartJson();
        assertThat(userPerDay)
                .contains("\"labels\":[\"2026-12-01\",\"2026-12-02\",\"2026-12-03\"]")
                .doesNotContain("2026-12-04")
                .contains("\"label\":\"alice\"")
                .contains("\"data\":[12.00,0.00,0.00]")
                .contains("\"stacked\":false");

        bean.setChartSeries("model");
        bean.setChartMode("cumulative");
        String modelCumulative = bean.getUsageChartJson();
        assertThat(modelCumulative)
                .contains("\"labels\":[\"2026-12-01\",\"2026-12-02\",\"2026-12-03\"]")
                .doesNotContain("2026-12-04")
                .contains("\"label\":\"(unknown)\"")
                .contains("\"data\":[2.00,2.00,2.00]")
                .contains("\"label\":\"gpt-4o\"")
                .contains("\"data\":[10.00,10.00,10.00]")
                .contains("\"stacked\":true");
    }

    private static UsageBean beanWithAllocation(BigDecimal includedCredits) {
        YearMonth month = YearMonth.of(2026, 11);
        MonthlyUsageReport report = report(month, List.of(), includedCredits, false, UsageDataSource.API);
        return beanWithReport(report, mock(FacesContext.class));
    }

    private static UsageBean beanWithReport(MonthlyUsageReport report, FacesContext facesContext) {
        return beanWithReportAndToday(report, LocalDate.now(ZoneOffset.UTC), facesContext);
    }

    private static UsageBean beanWithReport(MonthlyUsageReport report,
                                            YearMonth currentMonth,
                                            FacesContext facesContext) {
        return beanWithReportAndToday(report, currentMonth.atDay(1), facesContext);
    }

    private static UsageBean beanWithReportAndToday(MonthlyUsageReport report,
                                                    LocalDate todayUtc,
                                                    FacesContext facesContext) {
        YearMonth month = report.getYearMonth();
        CopilotUsageService service = mock(CopilotUsageService.class);
        when(service.findUsage("alice", month.toString(), false)).thenReturn(report);
        UsageBean bean = new UsageBean() {
            @Override
            LocalDate todayUtc() {
                return todayUtc;
            }
        };
        bean.usageService = service;
        bean.setLogin("alice");
        bean.setYearMonth(month);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.restoreFromParams();
        }
        return bean;
    }

    private static MonthlyUsageReport report(YearMonth month,
                                             List<DailyUsage> dailyUsages,
                                             BigDecimal includedCredits,
                                             boolean includedCreditsUnavailable,
                                             UsageDataSource dataSource) {
        return new MonthlyUsageReport(
                "org", "alice", month, dailyUsages, Instant.EPOCH,
                month.atEndOfMonth(),
                includedCredits, includedCreditsUnavailable,
                null, null, false, false, false, dataSource);
    }

    private static UsageBean beanWithFixedCurrentMonth(YearMonth currentMonth) {
        LocalDate fixedToday = currentMonth.atDay(15);
        return new UsageBean() {
            @Override
            LocalDate todayUtc() {
                return fixedToday;
            }
        };
    }
}
