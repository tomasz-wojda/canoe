/*
 * File: src/main/groovy/canoe/ste/SteMain.groovy
 * Purpose: Command-line entrypoint printing JSON STE100 evaluation output for summary verification.
 */
package canoe.ste

import groovy.json.JsonOutput

class SteMain {

    /**
     * Evaluates CLI argument text with SteChecker and prints single-line JSON to stdout.
     * Inputs: args (String[] where joined arguments form the summary text).
     * Output: void (writes JSON to standard output).
     */
    static void main(String[] args) {
        String input = (args ?: ([] as String[])).join(' ')
        // SteChecker.check computes ste_percent and remaining disclosure fields
        Map<String, Object> report = SteChecker.check(input)
        // JsonOutput.toJson serializes the report Map to UTF-8 JSON
        println(JsonOutput.toJson(report))
    }
}
