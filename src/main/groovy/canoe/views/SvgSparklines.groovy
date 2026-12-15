/*
 * File: src/main/groovy/canoe/views/SvgSparklines.groovy
 * Purpose: Renders accessible, CSP-compliant inline SVG sparkline charts for Dashboard
 *          throughput, latency, and hardware history series without client-side JS libraries.
 */
package canoe.views

import canoe.markdown.HtmlEscaper

class SvgSparklines {

    /**
     * Builds an inline <svg viewBox="0 0 240 48"> polyline + shaded area chart from numeric samples.
     * Inputs: label (String accessible chart name), values (List<Number> nullable points),
     *         fixedMax (Number optional ceiling such as 100 for percentages), unit (String unit label).
     * Output: Escaped HTML/SVG String.
     */
    static String renderSparkline(String label, List<Number> values, Number fixedMax = null, String unit = '') {
        // HtmlEscaper.esc escapes accessible aria-label text
        String safeLabel = HtmlEscaper.esc("${label}${unit ? ' (' + unit + ')' : ''}")
        List<Double> clean = (values ?: [])
            .findAll { it != null && Double.isFinite(it.doubleValue()) }
            .collect { Math.max(0.0d, it.doubleValue()) }

        if (clean.isEmpty()) {
            return "<svg class=\"sparkline sparkline--empty\" viewBox=\"0 0 240 48\" role=\"img\" aria-label=\"${safeLabel}: no samples yet\">" +
                "<line x1=\"4\" y1=\"40\" x2=\"236\" y2=\"40\" stroke=\"#d0d7de\" stroke-width=\"1.5\" stroke-dasharray=\"4 4\"/>" +
                "</svg>"
        }

        if (clean.size() == 1) {
            clean = [clean[0], clean[0]]
        }

        double maxVal = fixedMax != null ? Math.max(1.0d, fixedMax.doubleValue()) : Math.max(1.0d, clean.max())
        int count = clean.size()
        double left = 4.0d
        double width = 232.0d
        double top = 6.0d
        double height = 36.0d
        double bottom = top + height

        List<String> points = []
        clean.eachWithIndex { Double v, int i ->
            double x = left + (width * i / Math.max(1, count - 1))
            double clamped = Math.min(maxVal, Math.max(0.0d, v))
            double y = bottom - ((clamped / maxVal) * height)
            points << String.format(Locale.ROOT, '%.1f,%.1f', x, y)
        }

        String polyPoints = points.join(' ')
        String areaPoints = String.format(Locale.ROOT, '%.1f,%.1f %s %.1f,%.1f', left, bottom, polyPoints, left + width, bottom)

        return "<svg class=\"sparkline\" viewBox=\"0 0 240 48\" role=\"img\" aria-label=\"${safeLabel}\">" +
            "<polygon points=\"${areaPoints}\" fill=\"#dbe9fb\" opacity=\"0.65\"/>" +
            "<polyline points=\"${polyPoints}\" fill=\"none\" stroke=\"#0b4fb3\" stroke-width=\"2\" stroke-linejoin=\"round\" stroke-linecap=\"round\"/>" +
            "</svg>"
    }
}
