package io.github.marutabis5.copilotviewer.faces.chart;

import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UsageTrendChartJsonBuilderTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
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
        assertThat(json).contains("\"data\":[10.00,15.00]");
        assertThat(json).contains("\"fill\":true");
        assertThat(json).contains("\"stack\":\"gross\"");
        assertThat(json).contains("\"stacked\":true");

        JsonNode root = MAPPER.readTree(json);
        JsonNode yTitle = root.path("options").path("scales").path("y").path("title");
        assertThat(yTitle.path("display").asBoolean()).isTrue();
        assertThat(yTitle.path("text").asString()).isEqualTo("AI Credits");
        assertThat(root.path("options").path("interaction").path("mode").asString()).isEqualTo("index");
        assertThat(root.path("options").path("interaction").path("intersect").asBoolean()).isFalse();
        assertThat(root.path("options").path("plugins").path("tooltip").path("mode").asString()).isEqualTo("index");
        assertThat(root.path("options").path("plugins").path("tooltip").path("intersect").asBoolean()).isFalse();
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
        assertThat(perDayJson).contains("\"data\":[12.00,0.00,5.00,0.00]");
        assertThat(perDayJson).contains("\"fill\":false");
        assertThat(perDayJson).contains("\"stacked\":false");
        assertThat(perDayJson).doesNotContain("\"stack\":");

        assertThat(cumulativeJson).contains("\"labels\":[\"2025-01-01\",\"2025-01-02\",\"2025-01-03\",\"2025-01-04\"]");
        assertThat(cumulativeJson).contains("\"data\":[12.00,12.00,17.00,17.00]");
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
        assertThat(json).contains("\"data\":[3.00,3.00,10.00]");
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
        assertThat(json).contains("\"data\":[0.00,4.00,0.00,0.00,0.00]");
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
    void buildPerModelSeries_aggregates_by_model_per_day_inDescendingTotalOrder() {
        DailyUsage first = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 10, 0, 10, 1.0),
                new UsageItem("Copilot", "AI Credits", "gpt-4.1", "credits", 3, 0, 3, 0.3)));
        DailyUsage second = new DailyUsage(LocalDate.of(2025, 1, 2), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 5, 0, 5, 0.5)));

        String json = builder.buildPerModelSeries(List.of(first, second), false);

        JsonNode root = MAPPER.readTree(json);
        JsonNode datasets = root.path("data").path("datasets");
        assertThat(datasets).hasSize(2);
        assertThat(datasets.get(0).path("label").asString()).isEqualTo("gpt-4o");
        assertThat(datasets.get(1).path("label").asString()).isEqualTo("gpt-4.1");
        assertThat(json).contains("\"labels\":[\"2025-01-01\",\"2025-01-02\"]");
        assertThat(json).contains("\"data\":[10.00,5.00]");
        assertThat(json).contains("\"data\":[3.00,0.00]");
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

        assertThat(json).contains("\"data\":[3.00,3.00]");
        assertThat(json).contains("\"data\":[10.00,15.00]");
        assertThat(json).contains("\"fill\":true");
        assertThat(json).contains("\"stack\":\"gross\"");
        assertThat(json).contains("\"stacked\":true");
        JsonNode yTitle = MAPPER.readTree(json).path("options").path("scales").path("y").path("title");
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
        // Totals: (unknown) = 7.00, gpt-4o = 6.00 -> descending order places (unknown) first.
        int unknownIdx = json.indexOf("\"label\":\"(unknown)\"");
        int gptIdx = json.indexOf("\"label\":\"gpt-4o\"");
        assertThat(unknownIdx).isGreaterThan(-1);
        assertThat(gptIdx).isGreaterThan(unknownIdx);
        assertThat(json).contains("\"data\":[3.00,3.00,7.00]");
        assertThat(json).contains("\"data\":[6.00,6.00,6.00]");
    }

    @Test
    void buildPerModelSeries_capsAtTop10AndAggregatesRemainingIntoOtherWithDistinctColors() {
        List<UsageItem> day1Items = new ArrayList<>();
        List<UsageItem> day2Items = new ArrayList<>();
        for (int i = 1; i <= 14; i++) {
            String model = "model-%02d".formatted(i);
            day1Items.add(new UsageItem("Copilot", "AI Credits", model, "credits", i * 10, 0, i * 10, 0.1));
            day2Items.add(new UsageItem("Copilot", "AI Credits", model, "credits", i, 0, i, 0.1));
        }
        DailyUsage day1 = new DailyUsage(LocalDate.of(2025, 1, 1), day1Items);
        DailyUsage day2 = new DailyUsage(LocalDate.of(2025, 1, 2), day2Items);

        String dailyJson = builder.buildPerModelSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 2), List.of(day1, day2), false);
        String cumulativeJson = builder.buildPerModelSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 2), List.of(day1, day2), true);

        JsonNode dailyDatasets = MAPPER.readTree(dailyJson).path("data").path("datasets");
        assertThat(dailyDatasets).hasSize(11);
        Set<String> borderColors = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            String expectedModel = "model-%02d".formatted(14 - i);
            assertThat(dailyDatasets.get(i).path("label").asString()).isEqualTo(expectedModel);
            borderColors.add(dailyDatasets.get(i).path("borderColor").asString());
        }
        JsonNode otherDataset = dailyDatasets.get(10);
        assertThat(otherDataset.path("label").asString()).isEqualTo("Other");
        // Remaining models: model-01..model-04 => day1 = 10+20+30+40 = 100, day2 = 1+2+3+4 = 10
        assertThat(otherDataset.path("data").get(0).decimalValue()).isEqualByComparingTo("100.00");
        assertThat(otherDataset.path("data").get(1).decimalValue()).isEqualByComparingTo("10.00");
        borderColors.add(otherDataset.path("borderColor").asString());
        assertThat(borderColors).hasSize(11);
        assertThat(otherDataset.path("borderColor").asString()).isEqualTo("#6c757d");

        JsonNode cumulativeOther = MAPPER.readTree(cumulativeJson).path("data").path("datasets").get(10);
        assertThat(cumulativeOther.path("data").get(0).decimalValue()).isEqualByComparingTo("100.00");
        assertThat(cumulativeOther.path("data").get(1).decimalValue()).isEqualByComparingTo("110.00");
    }

    @Test
    void buildPerModelSeries_avoidsCollisionWhenTopModelIsNamedOther() {
        List<UsageItem> items = new ArrayList<>();
        items.add(new UsageItem("Copilot", "AI Credits", "Other", "credits", 1000, 0, 1000, 1.0));
        for (int i = 1; i <= 11; i++) {
            items.add(new UsageItem("Copilot", "AI Credits", "m-%02d".formatted(i), "credits", i * 10, 0, i * 10, 0.1));
        }
        DailyUsage day1 = new DailyUsage(LocalDate.of(2025, 1, 1), items);

        String json = builder.buildPerModelSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 1), List.of(day1), false);

        JsonNode datasets = MAPPER.readTree(json).path("data").path("datasets");
        assertThat(datasets).hasSize(11);
        assertThat(datasets.get(0).path("label").asString()).isEqualTo("Other");
        assertThat(datasets.get(10).path("label").asString()).isEqualTo("Other (remaining)");
        // Remaining models: m-01 (10) + m-02 (20) = 30
        assertThat(datasets.get(10).path("data").get(0).decimalValue()).isEqualByComparingTo("30.00");
    }

    @Test
    void bigDecimalArithmetic_avoidsFloatingPointDriftAndRoundsToTwoDecimals() {
        DailyUsage day1 = new DailyUsage(LocalDate.of(2025, 1, 1), List.of(
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 0.1, 0, 0.1, 0.0),
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 0.2, 0, 0.2, 0.0),
                new UsageItem("Copilot", "AI Credits", "gpt-4o", "credits", 11288.349, 0, 11288.349, 0.0)));

        String singleJson = builder.buildSingleTotalSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 1), List.of(day1), "org", true);
        String modelJson = builder.buildPerModelSeries(
                LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 1), List.of(day1), false);

        assertThat(singleJson).contains("\"data\":[11288.65]");
        assertThat(modelJson).contains("\"data\":[11288.65]");
        assertThat(singleJson).doesNotContain("11288.649");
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
                .contains("\"data\":[0.00,0.00,0.00]");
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

        for (String json : List.of(singleJson, modelJson)) {
            assertThat(json)
                    .doesNotContain("<", ">", "&", "\u2028", "\u2029")
                    .contains("\\u003c", "\\u003e", "\\u0026", "\\u2028", "\\u2029");
            JsonNode root = MAPPER.readTree(json);
            assertThat(root.path("data").path("datasets").get(0).path("label").asString())
                    .isEqualTo(hostile);
        }
    }
}
