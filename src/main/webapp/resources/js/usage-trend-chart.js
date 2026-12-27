(function () {
    var NUMBER_FORMATTER = new Intl.NumberFormat('en-US', {
        minimumFractionDigits: 2,
        maximumFractionDigits: 2
    });

    window.usageTrendChartExtender = function () {
        var config = this.cfg && this.cfg.config;
        if (!config) {
            return;
        }
        config.options = config.options || {};
        config.options.interaction = Object.assign({}, config.options.interaction, {
            mode: 'index',
            intersect: false
        });
        config.options.plugins = config.options.plugins || {};
        var existingTooltip = config.options.plugins.tooltip || {};
        var existingCallbacks = existingTooltip.callbacks || {};
        config.options.plugins.tooltip = Object.assign({}, existingTooltip, {
            mode: 'index',
            intersect: false,
            filter: function (tooltipItem) {
                var chart = tooltipItem && tooltipItem.chart;
                var datasets = (chart && chart.data && chart.data.datasets)
                    || (config.data && config.data.datasets)
                    || [];
                if (datasets.length > 1) {
                    return tooltipItem.parsed && tooltipItem.parsed.y !== 0;
                }
                return true;
            },
            itemSort: function (a, b) {
                var ay = a.parsed && typeof a.parsed.y === 'number' ? a.parsed.y : 0;
                var by = b.parsed && typeof b.parsed.y === 'number' ? b.parsed.y : 0;
                if (by !== ay) {
                    return by - ay;
                }
                return a.datasetIndex - b.datasetIndex;
            },
            callbacks: Object.assign({}, existingCallbacks, {
                label: function (context) {
                    var label = context.dataset && context.dataset.label ? context.dataset.label : '';
                    var raw = context.parsed && typeof context.parsed.y === 'number' ? context.parsed.y : 0;
                    var formatted = NUMBER_FORMATTER.format(raw);
                    return label ? label + ': ' + formatted : formatted;
                }
            })
        });
    };
})();
