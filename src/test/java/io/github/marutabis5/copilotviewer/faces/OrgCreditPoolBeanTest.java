package io.github.marutabis5.copilotviewer.faces;

import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.MonthlyUsageReport;
import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class OrgCreditPoolBeanTest {

    private static final LocalDate TODAY_UTC = LocalDate.of(2026, 8, 15);
    private static final YearMonth CURRENT_MONTH = YearMonth.from(TODAY_UTC);

    @Test
    void missingMonth_defaultsToCurrentMonthAndExposesCapacity() {
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH, false))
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
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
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
        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH, false))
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
        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH, false))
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
        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH, false))
                .thenReturn(pageData(
                        overview(CURRENT_MONTH, BigDecimal.ZERO, new BigDecimal("10"), false),
                        emptyReport(CURRENT_MONTH)));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.isNoData()).isFalse();
    }

    @Test
    void dataSourceDisplayAndCanRefetchReflectProvenanceAndMonth() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(pageData(
                        overview(pastMonth, null, null, false, UsageDataSource.DATABASE),
                        emptyReport(pastMonth, pastMonth.atEndOfMonth(), UsageDataSource.DATABASE)));

        OrgCreditPoolBean bean = beanWithFixedToday();
        assertThat(bean.getDataSourceDisplay()).isEmpty();
        assertThat(bean.isCanRefetch()).isFalse();

        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();

        assertThat(bean.getDataSourceDisplay()).isEqualTo("Database");
        assertThat(bean.isCanRefetch()).isTrue();

        // Past month with API overview but DB daily chart is still refetchable
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(pageData(
                        overview(pastMonth, null, null, false, UsageDataSource.API),
                        emptyReport(pastMonth, pastMonth.atEndOfMonth(), UsageDataSource.DATABASE)));
        bean.restoreFromParams();
        assertThat(bean.isCanRefetch()).isTrue();

        // Past month with DB overview and unavailable daily chart is still refetchable
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(new CopilotUsageService.OrgCreditPoolPageData(
                        overview(pastMonth, null, null, false, UsageDataSource.DATABASE),
                        null, "Chart unavailable"));
        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.restoreFromParams();
        }
        assertThat(bean.isCanRefetch()).isTrue();

        when(usageService.getOrgCreditPoolPageData(CURRENT_MONTH, false))
                .thenReturn(pageData(
                        overview(CURRENT_MONTH, BigDecimal.TEN, null, false, UsageDataSource.API),
                        emptyReport(CURRENT_MONTH)));
        bean.setYearMonth(CURRENT_MONTH);
        bean.restoreFromParams();

        assertThat(bean.getDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(bean.isCanRefetch()).isFalse();
    }

    @Test
    void forceRefreshUsesLoadedOverviewMonthAndSwitchesSourceAndChartToApi() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        OrgCreditPoolOverview dbOverview = overview(pastMonth, null, null, false, UsageDataSource.DATABASE);
        OrgCreditPoolOverview refreshed = overview(pastMonth, null, BigDecimal.TEN, true, UsageDataSource.API);
        MonthlyUsageReport dbDaily = new MonthlyUsageReport(
                "test-org", "", pastMonth,
                List.of(new DailyUsage(pastMonth.atDay(1), List.of(
                        new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 5, 0, 5, 0.5)))),
                Instant.EPOCH, pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.DATABASE);
        MonthlyUsageReport refreshedDaily = new MonthlyUsageReport(
                "test-org", "", pastMonth,
                List.of(new DailyUsage(pastMonth.atDay(2), List.of(
                        new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 19, 0, 19, 1.9)))),
                Instant.parse("2026-08-01T12:00:00Z"), pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.API);

        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(new CopilotUsageService.OrgCreditPoolPageData(dbOverview, null, "old error"))
                .thenReturn(pageData(dbOverview, dbDaily));
        when(usageService.getOrgCreditPoolPageData(pastMonth, true))
                .thenReturn(pageData(refreshed, refreshedDaily));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.restoreFromParams();
            assertThat(bean.isChartUnavailable()).isTrue();
            bean.restoreFromParams();
            assertThat(bean.getUsageChartJson()).contains("5.00");
            // Simulate user editing the month picker without submitting
            bean.setYearMonth(pastMonth.minusMonths(2));
            bean.forceRefresh();
        }

        assertThat(bean.getCreditPool()).isSameAs(refreshed);
        assertThat(bean.getDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(bean.isCanRefetch()).isFalse();
        assertThat(bean.isChartUnavailable()).isFalse();
        assertThat(bean.getChartErrorMessage()).isNull();
        assertThat(bean.getUsageChartJson()).contains("19.00").doesNotContain("5.00");
        verify(usageService).getOrgCreditPoolPageData(pastMonth, true);
    }

    @Test
    void forceRefreshIsNoOpWhenNotRefetchable() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(pageData(
                        overview(pastMonth, null, null, false, UsageDataSource.API),
                        emptyReport(pastMonth, pastMonth.atEndOfMonth(), UsageDataSource.API)));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();
        bean.forceRefresh();

        verify(usageService).getOrgCreditPoolPageData(pastMonth, false);
        verifyNoMoreInteractions(usageService);
    }

    @Test
    void forceRefreshFailureRetainsDisplayedCachedOverviewAndChartAndEmitsError() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        OrgCreditPoolOverview dbOverview = overview(pastMonth, null, null, false, UsageDataSource.DATABASE);
        MonthlyUsageReport dbDaily = new MonthlyUsageReport(
                "test-org", "", pastMonth,
                List.of(new DailyUsage(pastMonth.atDay(1), List.of(
                        new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 8, 0, 8, 0.8)))),
                Instant.EPOCH, pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.DATABASE);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(pageData(dbOverview, dbDaily));
        when(usageService.getOrgCreditPoolPageData(pastMonth, true))
                .thenThrow(new GitHubApiException(502, "Bad gateway"));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();

        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.forceRefresh();
        }

        assertThat(bean.getCreditPool()).isSameAs(dbOverview);
        assertThat(bean.getDataSourceDisplay()).isEqualTo("Database");
        assertThat(bean.isCanRefetch()).isTrue();
        assertThat(bean.isError()).isTrue();
        assertThat(bean.isChartUnavailable()).isFalse();
        assertThat(bean.getUsageChartJson()).contains("8.00");
        ArgumentCaptor<FacesMessage> message = ArgumentCaptor.forClass(FacesMessage.class);
        verify(facesContext).addMessage(isNull(), message.capture());
        assertThat(message.getValue().getSeverity()).isEqualTo(FacesMessage.SEVERITY_ERROR);
        assertThat(message.getValue().getSummary()).contains("502");
    }

    @Test
    void forceRefreshPartialFailureRetainsCachedChartKeepsRefetchableAndShowsWarning() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        OrgCreditPoolOverview dbOverview = overview(pastMonth, null, null, false, UsageDataSource.DATABASE);
        OrgCreditPoolOverview refreshedOverview = overview(pastMonth, null, BigDecimal.TEN, true, UsageDataSource.API);
        MonthlyUsageReport dbDaily = new MonthlyUsageReport(
                "test-org", "", pastMonth,
                List.of(new DailyUsage(pastMonth.atDay(1), List.of(
                        new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 8, 0, 8, 0.8)))),
                Instant.EPOCH, pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.DATABASE);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(pageData(dbOverview, dbDaily));
        when(usageService.getOrgCreditPoolPageData(pastMonth, true))
                .thenReturn(new CopilotUsageService.OrgCreditPoolPageData(
                        refreshedOverview, null, "GitHub API Error (HTTP 503): Unavailable"));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();

        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.forceRefresh();
        }

        assertThat(bean.getCreditPool()).isSameAs(refreshedOverview);
        assertThat(bean.getDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(bean.getChartDataSourceDisplay()).isEqualTo("Database");
        assertThat(bean.getChartFetchedAtDisplay()).isEqualTo("1970-01-01 00:00:00 UTC");
        assertThat(bean.isCanRefetch()).isTrue();
        assertThat(bean.isChartDataAvailable()).isTrue();
        assertThat(bean.isChartUnavailable()).isTrue();
        assertThat(bean.getChartErrorMessage()).contains("503", "Unavailable");
        assertThat(bean.getUsageChartJson()).contains("8.00");
        ArgumentCaptor<FacesMessage> message = ArgumentCaptor.forClass(FacesMessage.class);
        verify(facesContext).addMessage(isNull(), message.capture());
        assertThat(message.getValue().getSeverity()).isEqualTo(FacesMessage.SEVERITY_WARN);
        assertThat(message.getValue().getSummary()).contains("Usage trend chart unavailable");
    }

    @Test
    void forceRefreshPartialFailureWithApiDailyReportKeepsRefetchableUntilRefreshSucceeds() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        OrgCreditPoolOverview dbOverview = overview(pastMonth, null, null, false, UsageDataSource.DATABASE);
        OrgCreditPoolOverview refreshedOverview = overview(pastMonth, null, BigDecimal.TEN, true, UsageDataSource.API);
        MonthlyUsageReport apiDaily = new MonthlyUsageReport(
                "test-org", "", pastMonth,
                List.of(new DailyUsage(pastMonth.atDay(1), List.of(
                        new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 8, 0, 8, 0.8)))),
                Instant.EPOCH, pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.API);
        MonthlyUsageReport refreshedDaily = new MonthlyUsageReport(
                "test-org", "", pastMonth,
                List.of(new DailyUsage(pastMonth.atDay(2), List.of(
                        new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 15, 0, 15, 1.5)))),
                Instant.parse("2026-08-01T12:00:00Z"), pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.API);

        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(pageData(dbOverview, apiDaily));
        when(usageService.getOrgCreditPoolPageData(pastMonth, true))
                .thenReturn(new CopilotUsageService.OrgCreditPoolPageData(
                        refreshedOverview, null, "GitHub API Error (HTTP 503): Unavailable"))
                .thenReturn(pageData(refreshedOverview, refreshedDaily));

        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();

        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.forceRefresh();
        }

        assertThat(bean.getCreditPool()).isSameAs(refreshedOverview);
        assertThat(bean.getDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(bean.isCanRefetch()).isTrue();
        assertThat(bean.isChartDataAvailable()).isTrue();
        assertThat(bean.isChartUnavailable()).isTrue();
        assertThat(bean.getUsageChartJson()).contains("8.00");

        bean.forceRefresh();

        assertThat(bean.isCanRefetch()).isFalse();
        assertThat(bean.isChartDataAvailable()).isTrue();
        assertThat(bean.isChartUnavailable()).isFalse();
        assertThat(bean.getChartErrorMessage()).isNull();
        assertThat(bean.getUsageChartJson()).contains("15.00").doesNotContain("8.00");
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
    void usageChartJson_usesReportCoverageEndDateEvenAfterUtcDateAdvances() {
        YearMonth month = YearMonth.of(2026, 8);
        LocalDate fetchedCutoff = LocalDate.of(2026, 8, 3);
        DailyUsage day1 = new DailyUsage(month.atDay(1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 12, 0, 12, 1.2),
                new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 3, 0, 3, 0.3)));
        MonthlyUsageReport dailyReport = new MonthlyUsageReport(
                "test-org", "", month, List.of(day1), Instant.parse("2026-08-03T23:59:59Z"),
                fetchedCutoff, null, false, null, null, false, false, false, UsageDataSource.API);

        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(month, false))
                .thenReturn(pageData(overview(month, BigDecimal.TEN), dailyReport));

        // Simulate toggling after UTC midnight rollover to Aug 4.
        OrgCreditPoolBean bean = beanWithFixedToday(LocalDate.of(2026, 8, 4));
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.getUsageChartJson())
                .contains("\"labels\":[\"2026-08-01\",\"2026-08-02\",\"2026-08-03\"]")
                .doesNotContain("2026-08-04")
                .contains("\"label\":\"test-org\"")
                .contains("\"data\":[15.00,0.00,0.00]")
                .contains("\"stacked\":false");

        bean.setChartSeries("model");
        bean.setChartMode("cumulative");
        assertThat(bean.getUsageChartJson())
                .contains("\"labels\":[\"2026-08-01\",\"2026-08-02\",\"2026-08-03\"]")
                .doesNotContain("2026-08-04")
                .contains("\"label\":\"gpt-4.1\"")
                .contains("\"data\":[3.00,3.00,3.00]")
                .contains("\"label\":\"gpt-4o\"")
                .contains("\"data\":[12.00,12.00,12.00]")
                .contains("\"stacked\":true");
    }

    @Test
    void usageChartJson_emptyDailyUsageStillProducesValidJson() {
        LocalDate shortToday = LocalDate.of(2026, 8, 3);
        YearMonth month = YearMonth.from(shortToday);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(month, false))
                .thenReturn(pageData(overview(month, BigDecimal.TEN), emptyReport(month, shortToday)));

        OrgCreditPoolBean bean = beanWithFixedToday(shortToday);
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.getUsageChartJson())
                .contains("\"labels\":[\"2026-08-01\",\"2026-08-02\",\"2026-08-03\"]")
                .contains("\"data\":[0.00,0.00,0.00]");

        bean.setChartSeries("model");
        assertThat(bean.getUsageChartJson())
                .contains("\"type\":\"line\"")
                .contains("\"labels\":[\"2026-08-01\",\"2026-08-02\",\"2026-08-03\"]")
                .doesNotContain("\"datasets\":");
    }

    @Test
    void chartFailure_preservesOverviewShowsWarningAndRecoversOnRefresh() {
        LocalDate shortToday = LocalDate.of(2026, 8, 3);
        YearMonth month = YearMonth.from(shortToday);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolPageData(month, false))
                .thenReturn(new CopilotUsageService.OrgCreditPoolPageData(
                        overview(month, BigDecimal.TEN), null, "GitHub API Error (HTTP 503): Unavailable"))
                .thenReturn(pageData(overview(month, BigDecimal.TEN), emptyReport(month, shortToday)));

        OrgCreditPoolBean bean = beanWithFixedToday(shortToday);
        bean.usageService = usageService;
        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.restoreFromParams();
        }

        assertThat(bean.isDataLoaded()).isTrue();
        assertThat(bean.isError()).isFalse();
        assertThat(bean.isChartUnavailable()).isTrue();
        assertThat(bean.getChartErrorMessage()).contains("503", "Unavailable");
        assertThat(bean.getUsageChartJson()).isEmpty();
        ArgumentCaptor<FacesMessage> message = ArgumentCaptor.forClass(FacesMessage.class);
        verify(facesContext).addMessage(isNull(), message.capture());
        assertThat(message.getValue().getSeverity()).isEqualTo(FacesMessage.SEVERITY_WARN);
        assertThat(message.getValue().getSummary()).contains("Usage trend chart unavailable");

        bean.restoreFromParams();
        assertThat(bean.isChartUnavailable()).isFalse();
        assertThat(bean.getChartErrorMessage()).isNull();
        assertThat(bean.getUsageChartJson())
                .contains("\"labels\":[\"2026-08-01\",\"2026-08-02\",\"2026-08-03\"]");
    }

    @Test
    void chartProvenanceDisplayReflectsDailyUsageReportState() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        Instant dbFetchedAt = Instant.parse("2026-07-15T09:30:45Z");
        Instant apiFetchedAt = Instant.parse("2026-08-02T14:20:00Z");

        MonthlyUsageReport dbDaily = new MonthlyUsageReport(
                "test-org", "", pastMonth, List.of(), dbFetchedAt, pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.DATABASE);
        MonthlyUsageReport apiDaily = new MonthlyUsageReport(
                "test-org", "", pastMonth, List.of(), apiFetchedAt, pastMonth.atEndOfMonth(),
                null, false, null, null, false, false, false, UsageDataSource.API);

        CopilotUsageService usageService = mock(CopilotUsageService.class);
        OrgCreditPoolBean bean = beanWithFixedToday();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);

        // Before loading anything
        assertThat(bean.getChartDataSourceDisplay()).isEmpty();
        assertThat(bean.getChartFetchedAtDisplay()).isEmpty();

        // Loaded from DATABASE
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(pageData(overview(pastMonth, null, null, false, UsageDataSource.DATABASE), dbDaily));
        bean.restoreFromParams();
        assertThat(bean.getChartDataSourceDisplay()).isEqualTo("Database");
        assertThat(bean.getChartFetchedAtDisplay()).isEqualTo("2026-07-15 09:30:45 UTC");

        // Loaded from API
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(pageData(overview(pastMonth, null, null, false, UsageDataSource.API), apiDaily));
        bean.restoreFromParams();
        assertThat(bean.getChartDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(bean.getChartFetchedAtDisplay()).isEqualTo("2026-08-02 14:20:00 UTC");

        // Unavailable chart (dailyUsageReport == null)
        when(usageService.getOrgCreditPoolPageData(pastMonth, false))
                .thenReturn(new CopilotUsageService.OrgCreditPoolPageData(
                        overview(pastMonth, null, null, false, UsageDataSource.DATABASE),
                        null, "Chart unavailable"));
        FacesContext facesContext = mock(FacesContext.class);
        try (var context = mockStatic(FacesContext.class)) {
            context.when(FacesContext::getCurrentInstance).thenReturn(facesContext);
            bean.restoreFromParams();
        }
        assertThat(bean.getChartDataSourceDisplay()).isEmpty();
        assertThat(bean.getChartFetchedAtDisplay()).isEmpty();
    }

    private static CopilotUsageService.OrgCreditPoolPageData pageData(
            OrgCreditPoolOverview overview, MonthlyUsageReport dailyReport) {
        return new CopilotUsageService.OrgCreditPoolPageData(overview, dailyReport);
    }

    private static MonthlyUsageReport emptyReport(YearMonth yearMonth) {
        return emptyReport(yearMonth, yearMonth.atEndOfMonth(), UsageDataSource.API);
    }

    private static MonthlyUsageReport emptyReport(YearMonth yearMonth, LocalDate coverageEndDate) {
        return emptyReport(yearMonth, coverageEndDate, UsageDataSource.API);
    }

    private static MonthlyUsageReport emptyReport(YearMonth yearMonth,
                                                  LocalDate coverageEndDate,
                                                  UsageDataSource dataSource) {
        return new MonthlyUsageReport("test-org", "", yearMonth, List.of(),
                coverageEndDate.atStartOfDay().toInstant(java.time.ZoneOffset.UTC),
                coverageEndDate, null, false, null, null, false, false, false, dataSource);
    }

    private static OrgCreditPoolOverview overview(YearMonth yearMonth, BigDecimal capacity) {
        return overview(yearMonth, capacity, null, false, UsageDataSource.API);
    }

    private static OrgCreditPoolOverview overview(YearMonth yearMonth, BigDecimal capacity,
                                                  BigDecimal additionalBudget,
                                                  boolean preventFurtherUsage) {
        return overview(yearMonth, capacity, additionalBudget, preventFurtherUsage, UsageDataSource.API);
    }

    private static OrgCreditPoolOverview overview(YearMonth yearMonth, BigDecimal capacity,
                                                  BigDecimal additionalBudget,
                                                  boolean preventFurtherUsage,
                                                  UsageDataSource dataSource) {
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
                Instant.EPOCH,
                dataSource);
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
