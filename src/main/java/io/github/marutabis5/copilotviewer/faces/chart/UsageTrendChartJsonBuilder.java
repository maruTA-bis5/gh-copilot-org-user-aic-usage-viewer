package io.github.marutabis5.copilotviewer.faces.chart;

import io.github.marutabis5.copilotviewer.domain.model.DailyUsage;
import io.github.marutabis5.copilotviewer.domain.model.UsageItem;
import software.xdev.chartjs.model.charts.LineChart;
import software.xdev.chartjs.model.data.LineData;
import software.xdev.chartjs.model.dataset.LineDataset;
import software.xdev.chartjs.model.options.LineOptions;
import software.xdev.chartjs.model.options.scale.Scales;
import software.xdev.chartjs.model.options.scale.cartesian.AbstractCartesianScaleOptions;
import software.xdev.chartjs.model.options.scale.cartesian.category.CategoryScaleOptions;
import software.xdev.chartjs.model.options.scale.cartesian.linear.LinearScaleOptions;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Builds Chart.js 4 line-chart configuration JSON for daily gross-usage trends.
 *
 * <p>All calendar-range builders generate a continuous, strictly ascending X-axis
 * covering every calendar day in the target window, filling missing days with
 * {@code 0.0} and aggregating duplicate entries for the same date. Null or blank
 * model names are normalized to {@value #UNKNOWN_MODEL}.</p>
 */
public class UsageTrendChartJsonBuilder {

    static final String UNKNOWN_MODEL = "(unknown)";

    private static final List<SeriesColor> COLOR_PALETTE = List.of(
            new SeriesColor("#0d6efd", "rgba(13, 110, 253, 0.30)"),
            new SeriesColor("#198754", "rgba(25, 135, 84, 0.30)"),
            new SeriesColor("#fd7e14", "rgba(253, 126, 20, 0.30)"),
            new SeriesColor("#6f42c1", "rgba(111, 66, 193, 0.30)"),
            new SeriesColor("#dc3545", "rgba(220, 53, 69, 0.30)"),
            new SeriesColor("#20c997", "rgba(32, 201, 151, 0.30)")
    );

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

        LineData data = LineChart.data().setLabels(labels);
        int colorIndex = 0;
        for (Map.Entry<String, List<Double>> series : seriesByName.entrySet()) {
            validateSeriesLength(labels, series);
            SeriesColor color = COLOR_PALETTE.get(colorIndex % COLOR_PALETTE.size());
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
            colorIndex++;
        }

        LineOptions options = LineChart.options()
                .setResponsive(true)
                .setMaintainAspectRatio(false)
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
     * Missing days are filled with {@code 0.0}; duplicate or unsorted entries are
     * summed and ordered chronologically.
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
     * Missing days are filled with {@code 0.0}; duplicate or unsorted entries are
     * summed and ordered chronologically. Entries outside {@code [startDate, endDate]}
     * are ignored.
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

        Map<LocalDate, Double> totalsByDate = new HashMap<>();
        for (DailyUsage day : dailyUsages) {
            Objects.requireNonNull(day, "dailyUsages must not contain null entries");
            LocalDate date = day.getDate();
            if (!date.isBefore(startDate) && !date.isAfter(endDate)) {
                totalsByDate.merge(date, day.getTotalGrossQuantity(), Double::sum);
            }
        }

        List<String> labels = new ArrayList<>(dates.size());
        List<Double> values = new ArrayList<>(dates.size());
        for (LocalDate date : dates) {
            labels.add(date.toString());
            values.add(totalsByDate.getOrDefault(date, 0.0));
        }

        Map<String, List<Double>> series = new LinkedHashMap<>();
        series.put(nonNullSeriesLabel, values);
        return buildChartJson(labels, series, cumulative);
    }

    /**
     * Builds a single total gross-credit series spanning from the earliest to the
     * latest date present in {@code dailyUsages}, strictly sorted chronologically
     * with missing days filled as {@code 0.0} and duplicate dates summed.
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
            return buildChartJson(List.of(), Map.of(nonNullSeriesLabel, List.of()), cumulative);
        }
        DateBounds bounds = findDateBounds(dailyUsages);
        return buildSingleTotalSeries(bounds.minDate(), bounds.maxDate(), dailyUsages, nonNullSeriesLabel, cumulative);
    }

    /**
     * Builds per-model gross-credit series covering every calendar day from the
     * first day of {@code yearMonth} through {@link #resolveEndDate(YearMonth, LocalDate)}.
     * Missing days are filled with {@code 0.0}; duplicate or unsorted entries are
     * summed and ordered chronologically; models are ordered alphabetically with
     * null or blank model names normalized to {@value #UNKNOWN_MODEL}.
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
     * Missing days are filled with {@code 0.0}; duplicate or unsorted entries are
     * summed and ordered chronologically; entries outside {@code [startDate, endDate]}
     * are ignored.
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

        Map<String, Map<LocalDate, Double>> totalsByModelAndDate = new TreeMap<>();
        for (DailyUsage day : dailyUsages) {
            Objects.requireNonNull(day, "dailyUsages must not contain null entries");
            LocalDate date = day.getDate();
            if (date.isBefore(startDate) || date.isAfter(endDate)) {
                continue;
            }
            for (UsageItem item : day.getItems()) {
                String model = normalizeModel(item.getModel());
                totalsByModelAndDate
                        .computeIfAbsent(model, key -> new HashMap<>())
                        .merge(date, item.getGrossQuantity(), Double::sum);
            }
        }

        List<String> labels = new ArrayList<>(dates.size());
        for (LocalDate date : dates) {
            labels.add(date.toString());
        }

        Map<String, List<Double>> seriesByModel = new LinkedHashMap<>();
        totalsByModelAndDate.forEach((model, totalsByDate) -> {
            List<Double> values = new ArrayList<>(dates.size());
            for (LocalDate date : dates) {
                values.add(totalsByDate.getOrDefault(date, 0.0));
            }
            seriesByModel.put(model, values);
        });

        return buildChartJson(labels, seriesByModel, cumulative);
    }

    /**
     * Builds per-model gross-credit series spanning from the earliest to the latest
     * date present in {@code dailyUsages}, strictly sorted chronologically with
     * missing days filled as {@code 0.0} and duplicate dates summed.
     * Returns an empty chart with no datasets when {@code dailyUsages} is empty.
     *
     * @param dailyUsages daily usage records (may be empty, unsorted, or contain duplicate dates)
     * @param cumulative  {@code true} for cumulative running totals, {@code false} for per-day values
     * @return serialized Chart.js 4 configuration JSON
     */
    public String buildPerModelSeries(List<DailyUsage> dailyUsages, boolean cumulative) {
        Objects.requireNonNull(dailyUsages, "dailyUsages must not be null");
        if (dailyUsages.isEmpty()) {
            return buildChartJson(List.of(), Map.of(), cumulative);
        }
        DateBounds bounds = findDateBounds(dailyUsages);
        return buildPerModelSeries(bounds.minDate(), bounds.maxDate(), dailyUsages, cumulative);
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

    private static List<Double> toChartValues(List<Double> perDayValues, boolean cumulative) {
        if (!cumulative) {
            return perDayValues;
        }
        List<Double> runningTotals = new ArrayList<>(perDayValues.size());
        double sum = 0d;
        for (Double value : perDayValues) {
            sum += value;
            runningTotals.add(sum);
        }
        return runningTotals;
    }

    private static void validateSeriesLength(List<String> labels, Map.Entry<String, List<Double>> series) {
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
