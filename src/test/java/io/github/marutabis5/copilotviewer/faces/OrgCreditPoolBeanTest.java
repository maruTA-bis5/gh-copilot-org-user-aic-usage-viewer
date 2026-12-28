package io.github.marutabis5.copilotviewer.faces;

import io.github.marutabis5.copilotviewer.domain.model.OrgCreditPoolOverview;
import io.github.marutabis5.copilotviewer.domain.model.UsageDataSource;
import io.github.marutabis5.copilotviewer.service.CopilotUsageService;
import io.github.marutabis5.copilotviewer.service.GitHubApiException;
import jakarta.faces.application.FacesMessage;
import jakarta.faces.context.FacesContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class OrgCreditPoolBeanTest {

    private static final YearMonth CURRENT_MONTH = YearMonth.of(2026, 8);

    @Test
    void missingMonth_defaultsToCurrentMonthAndExposesCapacity() {
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolOverview(CURRENT_MONTH, false))
                .thenReturn(overview(CURRENT_MONTH, BigDecimal.TEN));

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.getYearMonth()).isEqualTo(CURRENT_MONTH);
        assertThat(bean.isCapacityAvailable()).isTrue();
    }

    @Test
    void pastMonth_hidesCapacity() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolOverview(pastMonth, false))
                .thenReturn(overview(pastMonth, null));

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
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
        when(usageService.getOrgCreditPoolOverview(CURRENT_MONTH, false))
                .thenReturn(overview(CURRENT_MONTH, null));

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.isCapacityAvailable()).isFalse();
        assertThat(bean.isNoData()).isFalse();
    }

    @Test
    void currentMonth_with_zero_capacity_and_no_budget_is_noData() {
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolOverview(CURRENT_MONTH, false))
                .thenReturn(overview(CURRENT_MONTH, BigDecimal.ZERO));

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.isCapacityAvailable()).isTrue();
        assertThat(bean.isNoData()).isTrue();
    }

    @Test
    void currentMonth_with_additional_budget_is_not_treated_as_noData() {
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolOverview(CURRENT_MONTH, false))
                .thenReturn(overview(CURRENT_MONTH, BigDecimal.ZERO, new BigDecimal("10"), false));

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
        bean.usageService = usageService;
        bean.restoreFromParams();

        assertThat(bean.isNoData()).isFalse();
    }

    @Test
    void dataSourceDisplayAndCanRefetchReflectProvenanceAndMonth() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolOverview(pastMonth, false))
                .thenReturn(overview(pastMonth, null, null, false, UsageDataSource.DATABASE));

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
        assertThat(bean.getDataSourceDisplay()).isEmpty();
        assertThat(bean.isCanRefetch()).isFalse();

        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();

        assertThat(bean.getDataSourceDisplay()).isEqualTo("Database");
        assertThat(bean.isCanRefetch()).isTrue();

        when(usageService.getOrgCreditPoolOverview(CURRENT_MONTH, false))
                .thenReturn(overview(CURRENT_MONTH, BigDecimal.TEN, null, false, UsageDataSource.API));
        bean.setYearMonth(CURRENT_MONTH);
        bean.restoreFromParams();

        assertThat(bean.getDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(bean.isCanRefetch()).isFalse();
    }

    @Test
    void forceRefreshUsesLoadedOverviewMonthAndSwitchesSourceToApi() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        OrgCreditPoolOverview dbOverview = overview(pastMonth, null, null, false, UsageDataSource.DATABASE);
        OrgCreditPoolOverview refreshed = overview(pastMonth, null, BigDecimal.TEN, true, UsageDataSource.API);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolOverview(pastMonth, false)).thenReturn(dbOverview);
        when(usageService.getOrgCreditPoolOverview(pastMonth, true)).thenReturn(refreshed);

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();
        // Simulate user editing the month picker without submitting
        bean.setYearMonth(pastMonth.minusMonths(2));
        bean.forceRefresh();

        assertThat(bean.getCreditPool()).isSameAs(refreshed);
        assertThat(bean.getDataSourceDisplay()).isEqualTo("GitHub API");
        assertThat(bean.isCanRefetch()).isFalse();
        verify(usageService).getOrgCreditPoolOverview(pastMonth, true);
    }

    @Test
    void forceRefreshIsNoOpWhenNotRefetchable() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolOverview(pastMonth, false))
                .thenReturn(overview(pastMonth, null, null, false, UsageDataSource.API));

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
        bean.usageService = usageService;
        bean.setYearMonth(pastMonth);
        bean.restoreFromParams();
        bean.forceRefresh();

        verify(usageService).getOrgCreditPoolOverview(pastMonth, false);
        verifyNoMoreInteractions(usageService);
    }

    @Test
    void forceRefreshFailureRetainsDisplayedCachedOverviewAndEmitsError() {
        YearMonth pastMonth = CURRENT_MONTH.minusMonths(1);
        OrgCreditPoolOverview dbOverview = overview(pastMonth, null, null, false, UsageDataSource.DATABASE);
        CopilotUsageService usageService = mock(CopilotUsageService.class);
        when(usageService.getOrgCreditPoolOverview(pastMonth, false)).thenReturn(dbOverview);
        when(usageService.getOrgCreditPoolOverview(pastMonth, true))
                .thenThrow(new GitHubApiException(502, "Bad gateway"));

        OrgCreditPoolBean bean = beanWithFixedCurrentMonth();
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
        ArgumentCaptor<FacesMessage> message = ArgumentCaptor.forClass(FacesMessage.class);
        verify(facesContext).addMessage(isNull(), message.capture());
        assertThat(message.getValue().getSeverity()).isEqualTo(FacesMessage.SEVERITY_ERROR);
        assertThat(message.getValue().getSummary()).contains("502");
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

    private static OrgCreditPoolBean beanWithFixedCurrentMonth() {
        return new OrgCreditPoolBean() {
            @Override
            YearMonth currentUtcMonth() {
                return CURRENT_MONTH;
            }
        };
    }
}
