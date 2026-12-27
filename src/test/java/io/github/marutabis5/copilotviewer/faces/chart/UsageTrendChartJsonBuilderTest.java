package io.github.marutabis5.copilotviewer.faces.chart;

import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UsageTrendChartJsonBuilderTest {

    private final UsageTrendChartJsonBuilder builder = new UsageTrendChartJsonBuilder();

    @Test
    void resolveEndDate_capsCurrentMonthAtTodayUtcAndUsesMonthEndForPastMonths() {
        LocalDate today = LocalDate.of(2026, 12, 15);

        assertThat(UsageTrendChartJsonBuilder.resolveEndDate(YearMonth.of(2026, 12), today))
                .isEqualTo(today);
        assertThat(UsageTrendChartJsonBuilder.resolveEndDate(YearMonth.of(2025, 2), today))
                .isEqualTo(LocalDate.of(2025, 2, 28));
        assertThat(UsageTrendChartJsonBuilder.resolveEndDate(YearMonth.of(2024, 2), today))
                .isEqualTo(LocalDate.of(2024, 2, 29));
    }

    @Test
    void buildSingleTotalSeries_includes_label_dataset_and_cumulative_values() {
        DailyUsage first = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10, 0, 10, 1.0)));
        DailyUsage second = new DailyUsage(LocalDate.of(2025, 1, 2), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 5, 0, 5, 0.5)));

        String json = builder.buildSingleTotalSeries(List.of(first, second), "octocat", true);

        assertThat(json).contains("\"type\":\"line\"");
        assertThat(json).contains("\"labels\":[\"2025-01-01\",\"2025-01-02\"]");
        assertThat(json).contains("\"label\":\"octocat\"");
        assertThat(json).contains("\"data\":[10.0,15.0]");
        assertThat(json).contains("\"fill\":true");
        assertThat(json).contains("\"stack\":\"gross\"");
        assertThat(json).contains("\"stacked\":true");
        JsonNode yTitle = JsonMapper.builder().build().readTree(json)
                .path("options").path("scales").path("y").path("title");
        assertThat(yTitle.path("display").asBoolean()).isTrue();
        assertThat(yTitle.path("text").asString()).isEqualTo("AI Credits");
    }

    @Test
    void buildSingleTotalSeries_sortsUnsortedDates_mergesDuplicates_andFillsZeroDays() {
        DailyUsage day3 = new DailyUsage(LocalDate.of(2025, 1, 3), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 5, 0, 5, 0.5)));
        DailyUsage day1a = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10, 0, 10, 1.0)));
        DailyUsage day1b = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 2, 0, 2, 0.2)));

        String perDayJson = builder.buildSingleTotalSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 4),
                List.of(day3, day1a, day1b), "octocat", false);
        String cumulativeJson = builder.buildSingleTotalSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 4),
                List.of(day3, day1a, day1b), "octocat", true);

        assertThat(perDayJson).contains("\"labels\":[\"2025-01-01\",\"2025-01-02\",\"2025-01-03\",\"2025-01-04\"]");
        assertThat(perDayJson).contains("\"data\":[12.0,0.0,5.0,0.0]");
        assertThat(perDayJson).contains("\"fill\":false");
        assertThat(perDayJson).contains("\"stacked\":false");
        assertThat(perDayJson).doesNotContain("\"stack\":");

        assertThat(cumulativeJson).contains("\"labels\":[\"2025-01-01\",\"2025-01-02\",\"2025-01-03\",\"2025-01-04\"]");
        assertThat(cumulativeJson).contains("\"data\":[12.0,12.0,17.0,17.0]");
        assertThat(cumulativeJson).contains("\"stacked\":true");
    }

    @Test
    void buildSingleTotalSeries_convenienceOverload_sortsAndFillsGaps() {
        DailyUsage day3 = new DailyUsage(LocalDate.of(2025, 1, 3), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 7, 0, 7, 0.7)));
        DailyUsage day1 = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 3, 0, 3, 0.3)));

        String json = builder.buildSingleTotalSeries(List.of(day3, day1), "octocat", true);

        assertThat(json).contains("\"labels\":[\"2025-01-01\",\"2025-01-02\",\"2025-01-03\"]");
        assertThat(json).contains("\"data\":[3.0,3.0,10.0]");
    }

    @Test
    void buildSingleTotalSeries_forCurrentMonth_stopsAtTodayUtc() {
        YearMonth currentMonth = YearMonth.of(2026, 12);
        LocalDate todayUtc = LocalDate.of(2026, 12, 5);
        DailyUsage day2 = new DailyUsage(LocalDate.of(2026, 12, 2), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 4, 0, 4, 0.4)));
        DailyUsage futureDay = new DailyUsage(LocalDate.of(2026, 12, 6), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 99, 0, 99, 9.9)));

        String json = builder.buildSingleTotalSeries(
                currentMonth, todayUtc, List.of(day2, futureDay), "octocat", false);

        assertThat(json).contains("\"labels\":[\"2026-12-01\",\"2026-12-02\",\"2026-12-03\",\"2026-12-04\",\"2026-12-05\"]");
        assertThat(json).doesNotContain("2026-12-06");
        assertThat(json).contains("\"data\":[0.0,4.0,0.0,0.0,0.0]");
    }

    @Test
    void buildSingleTotalSeries_forPastMonth_includesAllCalendarDays() {
        YearMonth feb2025 = YearMonth.of(2025, 2);
        LocalDate todayUtc = LocalDate.of(2026, 12, 5);
        DailyUsage day14 = new DailyUsage(LocalDate.of(2025, 2, 14), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 8, 0, 8, 0.8)));

        String json = builder.buildSingleTotalSeries(
                feb2025, todayUtc, List.of(day14), "octocat", false);

        String expectedLabels = IntStream.rangeClosed(1, 28)
                .mapToObj(day -> "\"2025-02-%02d\"".formatted(day))
                .reduce((a, b) -> a + "," + b)
                .orElseThrow();
        assertThat(json).contains("\"labels\":[" + expectedLabels + "]");
    }

    @Test
    void buildPerModelSeries_aggregates_by_model_per_day() {
        DailyUsage first = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10, 0, 10, 1.0),
                new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 3, 0, 3, 0.3)));
        DailyUsage second = new DailyUsage(LocalDate.of(2025, 1, 2), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 5, 0, 5, 0.5)));

        String json = builder.buildPerModelSeries(List.of(first, second), false);

        assertThat(json).contains("\"labels\":[\"2025-01-01\",\"2025-01-02\"]");
        assertThat(json).contains("\"label\":\"gpt-4.1\"");
        assertThat(json).contains("\"label\":\"gpt-4o\"");
        assertThat(json).contains("\"data\":[3.0,0.0]");
        assertThat(json).contains("\"data\":[10.0,5.0]");
        assertThat(json).contains("\"fill\":false");
        assertThat(json).contains("\"stacked\":false");
        assertThat(json).doesNotContain("\"stack\":");
    }

    @Test
    void buildPerModelSeries_aggregates_and_accumulates_when_enabled() {
        DailyUsage first = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10, 0, 10, 1.0),
                new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 3, 0, 3, 0.3)));
        DailyUsage second = new DailyUsage(LocalDate.of(2025, 1, 2), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 5, 0, 5, 0.5)));

        String json = builder.buildPerModelSeries(List.of(first, second), true);

        assertThat(json).contains("\"data\":[3.0,3.0]");
        assertThat(json).contains("\"data\":[10.0,15.0]");
        assertThat(json).contains("\"fill\":true");
        assertThat(json).contains("\"stack\":\"gross\"");
        assertThat(json).contains("\"stacked\":true");
        JsonNode yTitle = JsonMapper.builder().build().readTree(json)
                .path("options").path("scales").path("y").path("title");
        assertThat(yTitle.path("display").asBoolean()).isTrue();
        assertThat(yTitle.path("text").asString()).isEqualTo("AI Credits");
    }

    @Test
    void buildPerModelSeries_handlesUnsortedDuplicatesGapsAndBlankModels() {
        DailyUsage day3 = new DailyUsage(LocalDate.of(2025, 1, 3), List.of(
                new UsageItem("Copilot", "AI Credits", "", "credits", 4, 0, 4, 0.4)));
        DailyUsage day1a = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", null, "credits", 2, 0, 2, 0.2),
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 6, 0, 6, 0.6)));
        DailyUsage day1b = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "   ", "credits", 1, 0, 1, 0.1)));

        String json = builder.buildPerModelSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 3),
                List.of(day3, day1a, day1b), true);

        assertThat(json).contains("\"labels\":[\"2025-01-01\",\"2025-01-02\",\"2025-01-03\"]");
        int unknownIdx = json.indexOf("\"label\":\"(unknown)\"");
        int gptIdx = json.indexOf("\"label\":\"gpt-4o\"");
        assertThat(unknownIdx).isGreaterThan(-1);
        assertThat(gptIdx).isGreaterThan(unknownIdx);
        assertThat(json).contains("\"data\":[3.0,3.0,7.0]");
        assertThat(json).contains("\"data\":[6.0,6.0,6.0]");
    }

    @Test
    void emptyDailyUsages_produceValidJsonForBothSeriesModes() {
        YearMonth month = YearMonth.of(2026, 12);
        LocalDate today = LocalDate.of(2026, 12, 3);

        String singleRangeJson = builder.buildSingleTotalSeries(month, today, List.of(), "octocat", false);
        String modelRangeJson = builder.buildPerModelSeries(month, today, List.of(), false);
        String singleEmptyJson = builder.buildSingleTotalSeries(List.of(), "octocat", false);
        String modelEmptyJson = builder.buildPerModelSeries(List.of(), false);

        assertThat(singleRangeJson)
                .contains("\"labels\":[\"2026-12-01\",\"2026-12-02\",\"2026-12-03\"]")
                .contains("\"data\":[0.0,0.0,0.0]");
        assertThat(modelRangeJson)
                .contains("\"type\":\"line\"")
                .contains("\"labels\":[\"2026-12-01\",\"2026-12-02\",\"2026-12-03\"]")
                .doesNotContain("\"datasets\":");
        assertThat(singleEmptyJson)
                .contains("\"type\":\"line\"")
                .contains("\"label\":\"octocat\"")
                .doesNotContain("\"labels\":")
                .doesNotContain("\"data\":[");
        assertThat(modelEmptyJson)
                .contains("\"type\":\"line\"")
                .doesNotContain("\"datasets\":")
                .doesNotContain("\"label\":");
    }

    @Test
    void buildRangeSeries_rejectsStartDateAfterEndDate() {
        assertThatThrownBy(() -> builder.buildSingleTotalSeries(
                LocalDate.of(2025, 1, 5), LocalDate.of(2025, 1, 4), List.of(), "octocat", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.buildPerModelSeries(
                LocalDate.of(2025, 1, 5), LocalDate.of(2025, 1, 4), List.of(), false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void chartJson_escapesScriptSensitiveCharactersAndPreservesValuesWhenParsed() {
        String hostile = "</script><script>alert(1)</script>&\u2028\u2029";
        DailyUsage day = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", hostile, "credits", 5, 0, 5, 0.5)));

        String singleJson = builder.buildSingleTotalSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 1), List.of(day), hostile, false);
        String modelJson = builder.buildPerModelSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 1), List.of(day), false);

        JsonMapper mapper = JsonMapper.builder().build();
        for (String json : List.of(singleJson, modelJson)) {
            assertThat(json)
                    .doesNotContain("<", ">", "&", "\u2028", "\u2029")
                    .contains("\\u003c", "\\u003e", "\\u0026", "\\u2028", "\\u2029");
            JsonNode root = mapper.readTree(json);
            assertThat(root.path("data").path("datasets").get(0).path("label").asString())
                    .isEqualTo(hostile);
        }
    }
}
