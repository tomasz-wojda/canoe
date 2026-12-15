/*
 * File: src/main/groovy/canoe/markdown/MarkdownRenderer.groovy
 * Purpose: Converts untrusted LLM Markdown output into XSS-safe HTML without third-party
 *          libraries, preserving literal newlines inside <pre><code> blocks via '&#10;'
 *          so single-line Server-Sent Events (SSE) never flatten code indentation.
 */
package canoe.markdown

class MarkdownRenderer {
    private static final java.util.regex.Pattern INLINE_CODE_PATTERN = ~/`([^`\n]+)`/
    private static final java.util.regex.Pattern LINK_PATTERN = ~/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/
    private static final java.util.regex.Pattern BOLD_PATTERN = ~/\*\*([^*]+)\*\*/
    private static final java.util.regex.Pattern ITALIC_PATTERN = ~/(?<!\*)\*([^*\n]+)\*(?!\*)/

    /**
     * Renders a full or streaming-partial Markdown document into escaped HTML fragments.
     * Inputs: rawMarkdown (String untrusted Markdown text).
     * Output: Safe HTML String with '&#10;'-encoded code newlines and copy buttons.
     */
    static String render(String rawMarkdown) {
        if (rawMarkdown == null || rawMarkdown.isEmpty()) {
            return ''
        }
        String normalized = rawMarkdown.replace('\r\n', '\n').replace('\r', '\n')
        String[] lines = normalized.split('\n', -1)
        StringBuilder out = new StringBuilder()

        boolean inFence = false
        String fenceLang = ''
        List<String> fenceLines = []
        List<String> paragraphLines = []
        List<String> listItems = []
        boolean orderedList = false
        List<String> tableLines = []

        Closure flushParagraph = {
            if (!paragraphLines.isEmpty()) {
                String joined = paragraphLines.collect { String l -> renderInline(l) }.join('<br>')
                out << "<p>${joined}</p>"
                paragraphLines.clear()
            }
        }

        Closure flushList = {
            if (!listItems.isEmpty()) {
                String tag = orderedList ? 'ol' : 'ul'
                out << "<${tag}>"
                for (String item : listItems) {
                    out << "<li>${renderInline(item)}</li>"
                }
                out << "</${tag}>"
                listItems.clear()
            }
        }

        Closure flushTable = {
            if (!tableLines.isEmpty()) {
                out << renderTable(tableLines)
                tableLines.clear()
            }
        }

        for (String line : lines) {
            String trimmed = line.trim()
            if (trimmed.startsWith('```')) {
                flushParagraph.call()
                flushList.call()
                flushTable.call()
                if (!inFence) {
                    inFence = true
                    fenceLang = trimmed.substring(3).trim().replaceAll(/[^A-Za-z0-9_+.#-]/, '').take(32)
                    fenceLines.clear()
                } else {
                    out << renderCodeBlock(fenceLang, fenceLines)
                    inFence = false
                    fenceLang = ''
                    fenceLines.clear()
                }
                continue
            }

            if (inFence) {
                fenceLines << line
                continue
            }

            // Pipe-delimited Markdown table row detection
            if (trimmed.startsWith('|') && trimmed.endsWith('|') && trimmed.length() >= 3) {
                flushParagraph.call()
                flushList.call()
                tableLines << trimmed
                continue
            } else if (!tableLines.isEmpty()) {
                flushTable.call()
            }

            if (trimmed.isEmpty()) {
                flushParagraph.call()
                flushList.call()
                continue
            }

            // ATX headings (# through ####)
            def headingMatch = (line =~ /^(#{1,4})\s+(.+)$/)
            if (headingMatch.matches()) {
                flushParagraph.call()
                flushList.call()
                int level = headingMatch.group(1).length() + 1 // Map #..#### to h2..h5 inside chat cards
                int safeLevel = Math.min(5, level)
                out << "<h${safeLevel} class=\"md-h\">${renderInline(headingMatch.group(2).trim())}</h${safeLevel}>"
                continue
            }

            // Blockquote
            if (trimmed.startsWith('>')) {
                flushParagraph.call()
                flushList.call()
                String quoteText = trimmed.replaceFirst(/^>\s?/, '')
                out << "<blockquote class=\"md-quote\">${renderInline(quoteText)}</blockquote>"
                continue
            }

            // Unordered list item
            def ulMatch = (line =~ /^\s*[-*+]\s+(.+)$/)
            if (ulMatch.matches()) {
                flushParagraph.call()
                if (!listItems.isEmpty() && orderedList) {
                    flushList.call()
                }
                orderedList = false
                listItems << ulMatch.group(1)
                continue
            }

            // Ordered list item
            def olMatch = (line =~ /^\s*\d+\.\s+(.+)$/)
            if (olMatch.matches()) {
                flushParagraph.call()
                if (!listItems.isEmpty() && !orderedList) {
                    flushList.call()
                }
                orderedList = true
                listItems << olMatch.group(1)
                continue
            }

            flushList.call()
            paragraphLines << line
        }

        // Unclosed code fence during live streaming still renders cleanly as a code block
        if (inFence) {
            out << renderCodeBlock(fenceLang, fenceLines)
        }
        flushTable.call()
        flushList.call()
        flushParagraph.call()
        return out.toString()
    }

    /**
     * Renders a fenced code block with escaped content, '&#10;' newline entities, language badge, and Copy button.
     * Inputs: lang (String sanitized language label), lines (List<String> raw code lines).
     * Output: HTML String representing the code card.
     */
    private static String renderCodeBlock(String lang, List<String> lines) {
        // HtmlEscaper.esc escapes each code line; joining by '&#10;' survives single-line SSE '\n' -> ' ' collapse
        String escapedCode = lines.collect { String l -> HtmlEscaper.esc(l) }.join('&#10;')
        String langLabel = HtmlEscaper.esc(lang ?: 'code')
        return "<div class=\"code-card\">" +
            "<div class=\"code-card__head\"><span class=\"code-lang\">${langLabel}</span>" +
            "<button type=\"button\" class=\"button is-small is-light copy-code-btn\" data-copy-code=\"1\">Copy</button></div>" +
            "<pre class=\"code-pre\"><code>${escapedCode}</code></pre></div>"
    }

    /**
     * Renders a pipe-delimited Markdown table into a Bulma-styled HTML table.
     * Inputs: rawRows (List<String> trimmed pipe lines).
     * Output: Safe HTML table String.
     */
    private static String renderTable(List<String> rawRows) {
        if (rawRows.isEmpty()) {
            return ''
        }
        List<List<String>> parsedRows = rawRows.collect { String r ->
            String inner = r.substring(1, r.length() - 1)
            return inner.split(/\|/, -1).collect { String c -> c.trim() }
        }
        boolean hasSeparator = parsedRows.size() >= 2 && parsedRows[1].every { String c -> c ==~ /^:?-{2,}:?$/ }
        StringBuilder html = new StringBuilder('<div class="table-container"><table class="table is-fullwidth is-bordered is-narrow md-table">')
        if (hasSeparator) {
            html << '<thead><tr>'
            for (String cell : parsedRows[0]) {
                html << "<th>${renderInline(cell)}</th>"
            }
            html << '</tr></thead><tbody>'
            for (int i = 2; i < parsedRows.size(); i++) {
                html << '<tr>'
                for (String cell : parsedRows[i]) {
                    html << "<td>${renderInline(cell)}</td>"
                }
                html << '</tr>'
            }
            html << '</tbody>'
        } else {
            html << '<tbody>'
            for (List<String> row : parsedRows) {
                html << '<tr>'
                for (String cell : row) {
                    html << "<td>${renderInline(cell)}</td>"
                }
                html << '</tr>'
            }
            html << '</tbody>'
        }
        html << '</table></div>'
        return html.toString()
    }

    /**
     * Escapes raw HTML first, extracts inline code spans into placeholders so bold/italic regexes never alter code,
     * converts http/https links, bold, and italic spans, and restores escaped inline code tags.
     * Inputs: line (String single raw prose line).
     * Output: Safe inline HTML String.
     */
    static String renderInline(String line) {
        if (line == null || line.isEmpty()) {
            return ''
        }
        List<String> codePlaceholders = []
        // Extract raw `inline code` segments before HTML escaping so backticks preserve exact characters
        String withTokens = line.replaceAll(INLINE_CODE_PATTERN) { String fullMatch, String codeSpan ->
            int idx = codePlaceholders.size()
            // HtmlEscaper.esc escapes '<', '>', '&', quotes inside the code span
            codePlaceholders << "<code class=\"md-inline-code\">${HtmlEscaper.esc(codeSpan)}</code>"
            return "\u0000CODE${idx}\u0000"
        }

        // Escape all remaining prose characters so raw <script> or HTML tags render strictly as inert text
        String escaped = HtmlEscaper.esc(withTokens)

        // Convert [label](http(s)://...) links; javascript: or data: links do not match and remain inert text
        escaped = escaped.replaceAll(LINK_PATTERN) { String fullMatch, String linkLabel, String linkUrl ->
            return "<a href=\"${linkUrl}\" target=\"_blank\" rel=\"noopener noreferrer\">${linkLabel}</a>"
        }
        escaped = BOLD_PATTERN.matcher(escaped).replaceAll('<strong>$1</strong>')
        escaped = ITALIC_PATTERN.matcher(escaped).replaceAll('<em>$1</em>')

        // Restore inline code HTML fragments
        for (int i = 0; i < codePlaceholders.size(); i++) {
            escaped = escaped.replace("\u0000CODE${i}\u0000", codePlaceholders[i])
        }
        return escaped
    }
}
