/*
 * File: src/main/groovy/canoe/domain/TelemetrySnapshot.groovy
 * Purpose: Aggregates live LLM phase, throughput, context utilization, host hardware
 *          readings with REA provenance tags, 60-sample rolling history, and request totals
 *          for rendering the Dashboard and top-bar live LLM status pill.
 */
package canoe.domain

class TelemetrySnapshot {
    String phase = 'idle'
    String phaseLabel = 'Idle'
    String activeProviderName = 'LM Studio (Local)'
    String activeModelLabel = 'No model loaded'
    int activeStreams = 0
    Double liveDecodeTps
    Double lastDecodeTps
    Double lastPrefillTps
    Integer lastTtftMs
    String speedProvenance = Provenance.UNAVAILABLE
    Integer contextUsedTokens
    Integer contextMaxTokens
    String contextProvenance = Provenance.UNAVAILABLE
    Map<String, Object> lmStudio = [:]
    Map<String, Object> hardware = [:]
    List<Map<String, Object>> history = []
    List<Map<String, Object>> providerRollups = []
    List<Map<String, Object>> recentRequests = []
    Map<String, Object> totals = [:]
}
