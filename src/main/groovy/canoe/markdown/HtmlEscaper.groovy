/*
 * File: src/main/groovy/canoe/markdown/HtmlEscaper.groovy
 * Purpose: Centralizes HTML entity escaping and safe text clipping for all server-rendered
 *          views, SSE partial swaps, and Markdown HTML output in Canoe.
 */
package canoe.markdown

class HtmlEscaper {

    /**
     * Escapes '&', '<', '>', '"', and "'" in any object's string representation to prevent HTML/attribute XSS.
     * Inputs: value (Object nullable value to escape).
     * Output: HTML-safe String (empty string when value is null).
     */
    static String esc(Object value) {
        if (value == null) {
            return ''
        }
        return value.toString()
            .replace('&', '&amp;')
            .replace('<', '&lt;')
            .replace('>', '&gt;')
            .replace('"', '&quot;')
            .replace("'", '&#39;')
    }

    /**
     * Truncates a string to at most maxLen characters using a trailing Unicode horizontal ellipsis when clipped.
     * Inputs: value (Object nullable text), maxLen (int maximum character count >= 2).
     * Output: Clipped plain String (caller must still wrap in esc(...) when placing into HTML).
     */
    static String clip(Object value, int maxLen) {
        String text = (value ?: '').toString()
        int bound = Math.max(2, maxLen)
        return text.length() > bound ? (text.substring(0, bound - 1) + '…') : text
    }
}
