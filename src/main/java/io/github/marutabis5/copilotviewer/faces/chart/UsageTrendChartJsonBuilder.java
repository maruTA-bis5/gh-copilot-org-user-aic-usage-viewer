package io.github.marutabis5.copilotviewer.faces.chart;

import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import software.xdev.chartjs.model.charts.LineChart;
import software.xdev.chartjs.model.data.LineData;
import software.xdev.chartjs.model.dataset.LineDataset;
import software.xdev.chartjs.model.options.CoreInteractionOptions;
import software.xdev.chartjs.model.options.LineOptions;
import software.xdev.chartjs.model.options.Plugins;
import software.xdev.chartjs.model.options.scale.Scales;
import software.xdev.chartjs.model.options.scale.cartesian.AbstractCartesianScaleOptions;
import software.xdev.chartjs.model.options.scale.cartesian.category.CategoryScaleOptions;
import software.xdev.chartjs.model.options.scale.cartesian.linear.LinearScaleOptions;
import software.xdev.chartjs.model.options.tooltip.TooltipOptions;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Builds Chart.js 4 line-chart configuration JSON for daily gross-usage trends.
 *
 * <p>All calendar-range builders generate a continuous, strictly ascending X-axis
 * covering every calendar day in the target window, filling missing days with
 * {@code 0.00} and aggregating duplicate entries for the same date using
 * {@link BigDecimal} arithmetic rounded to 2 decimal places ({@link RoundingMode#HALF_UP}).
 * Null or blank model names are normalized to {@value #UNKNOWN_MODEL}. When more than
 * {@value #MAX_MODEL_SERIES} distinct models exist, the top {@value #MAX_MODEL_SERIES}
 * by total gross credits are displayed individually in descending order and the
 * remaining models are aggregated into a single {@value #OTHER_MODEL} series.</p>
 */
public class UsageTrendChartJsonBuilder {

    static final String UNKNOWN_MODEL = "(unknown)";
    static final String OTHER_MODEL = "Other";
    static final String OTHER_MODEL_FALLBACK = "Other (remaining)";
    static final int MAX_MODEL_SERIES = 10;

    private static final List<SeriesColor> COLOR_PALETTE = List.of(
            new SeriesColor("#0d6efd", "rgba(13, 110, 253, 0.30)"),
            new SeriesColor("#198754", "rgba(25, 135, 84, 0.30)"),
            new SeriesColor("#fd7e14", "rgba(253, 126, 20, 0.30)"),
            new SeriesColor("#6f42c1", "rgba(111, 66, 193, 0.30)"),
            new SeriesColor("#dc3545", "rgba(220, 53, 69, 0.30)"),
            new SeriesColor("#20c997", "rgba(32, 201, 151, 0.30)"),
            new SeriesColor("#d63384", "rgba(214, 51, 132, 0.30)"),
            new SeriesColor("#0dcaf0", "rgba(13, 202, 240, 0.30)"),
            new SeriesColor("#b45309", "rgba(180, 83, 9, 0.30)"),
            new SeriesColor("#343a40", "rgba(52, 58, 64, 0.30)")
    );
    private static final SeriesColor OTHER_COLOR =
            new SeriesColor("#6c757d", "rgba(108, 117, 125, 0.30)");

    /**
     * Resolves the inclusive X-axis end date for {@code yearMonth}.
     * For the current UTC month (the month containing {@code todayUtc}), returns
     * {@code todayUtc} so the chart matches the daily API fetch cutoff; otherwise
     * returns the last calendar day of {@code yearMonth}.
     *
     * @param yearMonth target calendar month
     * @param todayUtc  current date in UTC
     * @return inclusive end date for the chart X-axis
     */
    public static LocalDate resolveEndDate(YearMonth yearMonth, LocalDate todayUtc) {
        Objects.requireNonNull(yearMonth, "yearMonth must not be null");
        Objects.requireNonNull(todayUtc, "todayUtc must not be null");
        if (yearMonth.equals(YearMonth.from(todayUtc))) {
            return todayUtc;
        }
        return yearMonth.atEndOfMonth();
    }

    /**
     * Builds Chart.js 4 line-chart JSON from pre-aligned labels and series values.
     *
     * @param labels       ordered X-axis labels
     * @param seriesByName ordered map of series label to per-day numeric values matching {@code labels.size()}
     * @param cumulative   {@code true} to compute cumulative running totals with stacked area fill;
     *                     {@code false} for unstacked per-day lines
     * @return serialized Chart.js 4 configuration JSON
     * @throws IllegalArgumentException if any series length does not match {@code labels.size()}
     */
    public String buildChartJson(List<String> labels,
                                 Map<String, List<Double>> seriesByName,
                                 boolean cumulative) {
        Objects.requireNonNull(labels, "labels must not be null");
        Objects.requireNonNull(seriesByName, "seriesByName must not be null");

        Map<String, List<BigDecimal>> decimalSeries = new LinkedHashMap<>();
        seriesByName.forEach((name, values) -> {
            List<BigDecimal> converted = new ArrayList<>(values.size());
            for (Double value : values) {
                converted.add(BigDecimal.valueOf(value));
            }
            decimalSeries.put(name, converted);
        });
        return buildChartJsonDecimal(labels, decimalSeries, cumulative, null);
    }

    private String buildChartJsonDecimal(List<String> labels,
                                         Map<String, List<BigDecimal>> seriesByName,
                                         boolean cumulative,
                                         String aggregateSeriesLabel) {
        Objects.requireNonNull(labels, "labels must not be null");
        Objects.requireNonNull(seriesByName, "seriesByName must not be null");

        LineData data = LineChart.data().setLabels(labels);
        int colorIndex = 0;
        for (Map.Entry<String, List<BigDecimal>> series : seriesByName.entrySet()) {
            validateSeriesLength(labels, series);
            boolean isAggregateSeries = aggregateSeriesLabel != null
                    && aggregateSeriesLabel.equals(series.getKey());
            SeriesColor color = isAggregateSeries
                    ? OTHER_COLOR
                    : COLOR_PALETTE.get(colorIndex % COLOR_PALETTE.size());
            List<Number> values = new ArrayList<>(toChartValues(series.getValue(), cumulative));
            LineDataset dataset = new LineDataset()
                    .setLabel(series.getKey())
                    .setData(values)
                    .setBorderColor(color.borderColor())
                    .setBackgroundColor(color.backgroundColor())
                    .setFill(cumulative);
            if (cumulative) {
                dataset.setStack("gross");
            }
            data.addDataset(dataset);
            if (!isAggregateSeries) {
                colorIndex++;
            }
        }

        LineOptions options = LineChart.options()
                .setResponsive(true)
                .setMaintainAspectRatio(false)
                .setInteraction(new CoreInteractionOptions()
                        .setMode("index")
                        .setIntersect(false))
                .setPlugins(new Plugins()
                        .setTooltip(new TooltipOptions()
                                .setMode("index")
                                .setIntersect(false)))
                .setScales(new Scales()
                        .addScale("x", new CategoryScaleOptions().setStacked(cumulative))
                        .addScale("y", new LinearScaleOptions()
                                .setBeginAtZero(true)
                                .setStacked(cumulative)
                                .setTitle(new AbstractCartesianScaleOptions.Title()
                                        .setDisplay(true)
                                        .setText("AI Credits"))));

        return escapeForInlineScript(new LineChart(data, options).toJson());
    }

    private static String escapeForInlineScript(String json) {
        return json.replace("<", "\\u003c")
                .replace(">", "\\u003e")
                .replace("&", "\\u0026")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }

    /**
     * Builds a single total gross-credit series covering every calendar day from the
     * first day of {@code yearMonth} through {@link #resolveEndDate(YearMonth, LocalDate)}.
     * Missing days are filled with {@code 0.00}; duplicate or unsorted entries are
     * summed with {@link BigDecimal} precision and ordered chronologically.
     *
     * @param yearMonth   target calendar month
     * @param todayUtc    current date in UTC
     * @param dailyUsages daily usage records (may be empty, unsorted, or contain duplicate dates)
     * @param seriesLabel label for the single series
     * @param cumulative  {@code true} for cumulative running totals, {@code false} for per-day values
     * @return serialized Chart.js 4 configuration JSON
     */
    public String buildSingleTotalSeries(YearMonth yearMonth,
                                         LocalDate todayUtc,
                                         List<DailyUsage> dailyUsages,
                                         String seriesLabel,
                                         boolean cumulative) {
        LocalDate endDate = resolveEndDate(yearMonth, todayUtc);
        return buildSingleTotalSeries(yearMonth.atDay(1), endDate, dailyUsages, seriesLabel, cumulative);
    }

    /**
     * Builds a single total gross-credit series covering every calendar day from
     * {@code startDate} through {@code endDate} inclusive.
     * Missing days are filled with {@code 0.00}; duplicate or unsorted entries are
     * summed with {@link BigDecimal} precision and ordered chronologically.
     * Entries outside {@code [startDate, endDate]} are ignored.
     *
     * @param startDate   inclusive start date
     * @param endDate     inclusive end date (must not be before {@code startDate})
     * @param dailyUsages daily usage records (may be empty, unsorted, or contain duplicate dates)
     * @param seriesLabel label for the single series
     * @param cumulative  {@code true} for cumulative running totals, {@code false} for per-day values
     * @return serialized Chart.js 4 configuration JSON
     * @throws IllegalArgumentException if {@code startDate} is after {@code endDate}
     */
    public String buildSingleTotalSeries(LocalDate startDate,
                                         LocalDate endDate,
                                         List<DailyUsage> dailyUsages,
                                         String seriesLabel,
                                         boolean cumulative) {
        Objects.requireNonNull(dailyUsages, "dailyUsages must not be null");
        String nonNullSeriesLabel = Objects.requireNonNull(seriesLabel, "seriesLabel must not be null");
        List<LocalDate> dates = buildDateAxis(startDate, endDate);

        Map<LocalDate, BigDecimal> totalsByDate = new HashMap<>();
        for (DailyUsage day : dailyUsages) {
            Objects.requireNonNull(day, "dailyUsages must not contain null entries");
            LocalDate date = day.getDate();
            if (!date.isBefore(startDate) && !date.isAfter(endDate)) {
                for (UsageItem item : day.getItems()) {
                    totalsByDate.merge(date, BigDecimal.valueOf(item.getGrossQuantity()), BigDecimal::add);
                }
            }
        }

        List<String> labels = new ArrayList<>(dates.size());
        List<BigDecimal> values = new ArrayList<>(dates.size());
        for (LocalDate date : dates) {
            labels.add(date.toString());
            values.add(totalsByDate.getOrDefault(date, BigDecimal.ZERO));
        }

        Map<String, List<BigDecimal>> series = new LinkedHashMap<>();
        series.put(nonNullSeriesLabel, values);
        return buildChartJsonDecimal(labels, series, cumulative, null);
    }

    /**
     * Builds a single total gross-credit series spanning from the earliest to the
     * latest date present in {@code dailyUsages}, strictly sorted chronologically
     * with missing days filled as {@code 0.00} and duplicate dates summed with
     * {@link BigDecimal} precision.
     * Returns an empty chart with the configured series when {@code dailyUsages} is empty.
     *
     * @param dailyUsages daily usage records (may be empty, unsorted, or contain duplicate dates)
     * @param seriesLabel label for the single series
     * @param cumulative  {@code true} for cumulative running totals, {@code false} for per-day values
     * @return serialized Chart.js 4 configuration JSON
     */
    public String buildSingleTotalSeries(List<DailyUsage> dailyUsages,
                                         String seriesLabel,
                                         boolean cumulative) {
        Objects.requireNonNull(dailyUsages, "dailyUsages must not be null");
        String nonNullSeriesLabel = Objects.requireNonNull(seriesLabel, "seriesLabel must not be null");
        if (dailyUsages.isEmpty()) {
            return buildChartJsonDecimal(List.of(), Map.of(nonNullSeriesLabel, List.of()), cumulative, null);
        }
        DateBounds bounds = findDateBounds(dailyUsages);
        return buildSingleTotalSeries(bounds.minDate(), bounds.maxDate(), dailyUsages, nonNullSeriesLabel, cumulative);
    }

    /**
     * Builds per-model gross-credit series covering every calendar day from the
     * first day of {@code yearMonth} through {@link #resolveEndDate(YearMonth, LocalDate)}.
     * Missing days are filled with {@code 0.00}; duplicate or unsorted entries are
     * summed with {@link BigDecimal} precision and ordered chronologically; models are
     * ranked descending by total gross credits (tie-broken alphabetically) with
     * null or blank model names normalized to {@value #UNKNOWN_MODEL}. When more than
     * {@value #MAX_MODEL_SERIES} distinct models exist, remaining models are aggregated
     * into a trailing {@value #OTHER_MODEL} series.
     *
     * @param yearMonth   target calendar month
     * @param todayUtc    current date in UTC
     * @param dailyUsages daily usage records (may be empty, unsorted, or contain duplicate dates)
     * @param cumulative  {@code true} for cumulative running totals, {@code false} for per-day values
     * @return serialized Chart.js 4 configuration JSON
     */
    public String buildPerModelSeries(YearMonth yearMonth,
                                      LocalDate todayUtc,
                                      List<DailyUsage> dailyUsages,
                                      boolean cumulative) {
        LocalDate endDate = resolveEndDate(yearMonth, todayUtc);
        return buildPerModelSeries(yearMonth.atDay(1), endDate, dailyUsages, cumulative);
    }

    /**
     * Builds per-model gross-credit series covering every calendar day from
     * {@code startDate} through {@code endDate} inclusive.
     * Missing days are filled with {@code 0.00}; duplicate or unsorted entries are
     * summed with {@link BigDecimal} precision and ordered chronologically; entries
     * outside {@code [startDate, endDate]} are ignored. Models are ranked descending by
     * total gross credits (tie-broken alphabetically), keeping at most
     * {@value #MAX_MODEL_SERIES} individual models and aggregating any remaining models
     * into a single trailing {@value #OTHER_MODEL} series.
     *
     * @param startDate   inclusive start date
     * @param endDate     inclusive end date (must not be before {@code startDate})
     * @param dailyUsages daily usage records (may be empty, unsorted, or contain duplicate dates)
     * @param cumulative  {@code true} for cumulative running totals, {@code false} for per-day values
     * @return serialized Chart.js 4 configuration JSON
     * @throws IllegalArgumentException if {@code startDate} is after {@code endDate}
     */
    public String buildPerModelSeries(LocalDate startDate,
                                      LocalDate endDate,
                                      List<DailyUsage> dailyUsages,
                                      boolean cumulative) {
        Objects.requireNonNull(dailyUsages, "dailyUsages must not be null");
        List<LocalDate> dates = buildDateAxis(startDate, endDate);

        Map<String, Map<LocalDate, BigDecimal>> totalsByModelAndDate = new HashMap<>();
        Map<String, BigDecimal> windowTotalsByModel = new HashMap<>();
        for (DailyUsage day : dailyUsages) {
            Objects.requireNonNull(day, "dailyUsages must not contain null entries");
            LocalDate date = day.getDate();
            if (date.isBefore(startDate) || date.isAfter(endDate)) {
                continue;
            }
            for (UsageItem item : day.getItems()) {
                String model = normalizeModel(item.getModel());
                BigDecimal gross = BigDecimal.valueOf(item.getGrossQuantity());
                totalsByModelAndDate
                        .computeIfAbsent(model, key -> new HashMap<>())
                        .merge(date, gross, BigDecimal::add);
                windowTotalsByModel.merge(model, gross, BigDecimal::add);
            }
        }

        List<String> rankedModels = windowTotalsByModel.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, BigDecimal>, BigDecimal>comparing(Map.Entry::getValue)
                        .reversed()
                        .thenComparing(Map.Entry::getKey))
                .map(Map.Entry::getKey)
                .toList();

        List<String> labels = new ArrayList<>(dates.size());
        for (LocalDate date : dates) {
            labels.add(date.toString());
        }

        Map<String, List<BigDecimal>> seriesByModel = new LinkedHashMap<>();
        int individualCount = Math.min(MAX_MODEL_SERIES, rankedModels.size());
        for (int i = 0; i < individualCount; i++) {
            String model = rankedModels.get(i);
            Map<LocalDate, BigDecimal> totalsByDate = totalsByModelAndDate.get(model);
            List<BigDecimal> values = new ArrayList<>(dates.size());
            for (LocalDate date : dates) {
                values.add(totalsByDate.getOrDefault(date, BigDecimal.ZERO));
            }
            seriesByModel.put(model, values);
        }

        String aggregateLabel = null;
        if (rankedModels.size() > MAX_MODEL_SERIES) {
            aggregateLabel = resolveAggregateLabel(seriesByModel.keySet());
            List<BigDecimal> otherValues = new ArrayList<>(dates.size());
            for (LocalDate date : dates) {
                BigDecimal daySum = BigDecimal.ZERO;
                for (int i = MAX_MODEL_SERIES; i < rankedModels.size(); i++) {
                    String model = rankedModels.get(i);
                    daySum = daySum.add(totalsByModelAndDate.get(model).getOrDefault(date, BigDecimal.ZERO));
                }
                otherValues.add(daySum);
            }
            seriesByModel.put(aggregateLabel, otherValues);
        }

        return buildChartJsonDecimal(labels, seriesByModel, cumulative, aggregateLabel);
    }

    /**
     * Builds per-model gross-credit series spanning from the earliest to the latest
     * date present in {@code dailyUsages}, strictly sorted chronologically with
     * missing days filled as {@code 0.00} and duplicate dates summed with
     * {@link BigDecimal} precision.
     * Returns an empty chart with no datasets when {@code dailyUsages} is empty.
     *
     * @param dailyUsages daily usage records (may be empty, unsorted, or contain duplicate dates)
     * @param cumulative  {@code true} for cumulative running totals, {@code false} for per-day values
     * @return serialized Chart.js 4 configuration JSON
     */
    public String buildPerModelSeries(List<DailyUsage> dailyUsages, boolean cumulative) {
        Objects.requireNonNull(dailyUsages, "dailyUsages must not be null");
        if (dailyUsages.isEmpty()) {
            return buildChartJsonDecimal(List.of(), Map.of(), cumulative, null);
        }
        DateBounds bounds = findDateBounds(dailyUsages);
        return buildPerModelSeries(bounds.minDate(), bounds.maxDate(), dailyUsages, cumulative);
    }

    private static String resolveAggregateLabel(Set<String> existingLabels) {
        if (!existingLabels.contains(OTHER_MODEL)) {
            return OTHER_MODEL;
        }
        if (!existingLabels.contains(OTHER_MODEL_FALLBACK)) {
            return OTHER_MODEL_FALLBACK;
        }
        for (int suffix = 2; ; suffix++) {
            String candidate = OTHER_MODEL_FALLBACK + " " + suffix;
            if (!existingLabels.contains(candidate)) {
                return candidate;
            }
        }
    }

    private static List<LocalDate> buildDateAxis(LocalDate startDate, LocalDate endDate) {
        Objects.requireNonNull(startDate, "startDate must not be null");
        Objects.requireNonNull(endDate, "endDate must not be null");
        if (startDate.isAfter(endDate)) {
            throw new IllegalArgumentException(
                    "startDate (%s) must not be after endDate (%s).".formatted(startDate, endDate));
        }
        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate date = startDate; !date.isAfter(endDate); date = date.plusDays(1)) {
            dates.add(date);
        }
        return dates;
    }

    private static DateBounds findDateBounds(List<DailyUsage> dailyUsages) {
        LocalDate min = null;
        LocalDate max = null;
        for (DailyUsage day : dailyUsages) {
            Objects.requireNonNull(day, "dailyUsages must not contain null entries");
            LocalDate date = day.getDate();
            if (min == null || date.isBefore(min)) {
                min = date;
            }
            if (max == null || date.isAfter(max)) {
                max = date;
            }
        }
        return new DateBounds(min, max);
    }

    private static List<BigDecimal> toChartValues(List<BigDecimal> perDayValues, boolean cumulative) {
        List<BigDecimal> result = new ArrayList<>(perDayValues.size());
        if (!cumulative) {
            for (BigDecimal value : perDayValues) {
                result.add(round2(value));
            }
            return result;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (BigDecimal value : perDayValues) {
            sum = sum.add(value);
            result.add(round2(sum));
        }
        return result;
    }

    private static BigDecimal round2(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private static void validateSeriesLength(List<String> labels, Map.Entry<String, List<BigDecimal>> series) {
        if (series.getValue().size() != labels.size()) {
            throw new IllegalArgumentException(
                    "Series '%s' size (%d) does not match labels size (%d).".formatted(
                            series.getKey(), series.getValue().size(), labels.size()));
        }
    }

    private static String normalizeModel(String model) {
        if (model == null || model.isBlank()) {
            return UNKNOWN_MODEL;
        }
        return model;
    }

    private record DateBounds(LocalDate minDate, LocalDate maxDate) {
    }

    private record SeriesColor(String borderColor, String backgroundColor) {
    }
}
