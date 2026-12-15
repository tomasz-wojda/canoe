/*
 * File: src/test/groovy/canoe/MarkdownRendererTest.groovy
 * Purpose: Verifies XSS escaping, javascript: URL rejection, table/list/heading rendering,
 *          and preservation of '&#10;' code newlines across single-line SSE normalization.
 */
package canoe

import canoe.markdown.MarkdownRenderer
import org.junit.Assert
import org.junit.Test

class MarkdownRendererTest {

    /**
     * Verifies fenced code blocks preserve multi-line structure via '&#10;' even after
     * EventHub's single-line '\r?\n' -> ' ' replacement, and blocks raw <script> & javascript: XSS.
     * Inputs: none.
     * Output: void (JUnit assertions).
     */
    @Test
    void testCodeNewlinesPreservedOverSseAndXssBlocked() {
        String md = """# Architecture Plan
<script>alert('xss')</script>
Check [safe](https://example.com/docs) and [evil](javascript:alert(1)).

```groovy
def greet(String name) {
    println "Hello \${name}"
}
```

| Col A | Col B |
| --- | --- |
| **one** | `two <three>` |
"""
        String html = MarkdownRenderer.render(md)

        // Raw script tag must be escaped, never executable
        Assert.assertFalse(html.contains('<script>'))
        Assert.assertTrue(html.contains('&lt;script&gt;'))

        // javascript: link must not produce an <a href="javascript:..."> anchor
        Assert.assertFalse(html.contains('href="javascript:'))
        Assert.assertTrue(html.contains('href="https://example.com/docs"'))

        // Simulate EventHub single-line SSE normalization: html.replaceAll(/\r?\n/, ' ')
        String afterSseSingleLine = html.replaceAll(/\r?\n/, ' ')
        Assert.assertTrue(afterSseSingleLine.contains('def greet(String name) {&#10;    println &quot;Hello ${name}&quot;&#10;}'))

        // Table and inline code checks
        Assert.assertTrue(afterSseSingleLine.contains('<table'))
        Assert.assertTrue(afterSseSingleLine.contains('<strong>one</strong>'))
        Assert.assertTrue(afterSseSingleLine.contains('two &lt;three&gt;'))
        Assert.assertTrue(afterSseSingleLine.contains('data-copy-code="1"'))
    }
}
