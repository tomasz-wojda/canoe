/*
 * File: src/main/groovy/canoe/secrets/SecretVault.groovy
 * Purpose: Manages host-only API key persistence in .canoe/secrets/providers.secrets.json
 *          with owner-only OS file permissions, completely isolated from canoe.sqlite and UI views.
 */
package canoe.secrets

import canoe.domain.Ids
import canoe.domain.ValidationException
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

class SecretVault {
    private final File vaultFile
    private final Map<String, String> keysByConnection = [:]

    /**
     * Initializes the SecretVault backed by the given vault JSON file and loads existing keys if present.
     * Inputs: vaultFile (File path to .canoe/secrets/providers.secrets.json).
     * Output: Initialized thread-safe SecretVault instance.
     */
    SecretVault(File vaultFile) {
        this.vaultFile = vaultFile
        loadFromDisk()
    }

    /**
     * Loads and validates existing persisted credentials from disk under synchronized lock.
     * Inputs: none.
     * Output: void.
     */
    private synchronized void loadFromDisk() {
        keysByConnection.clear()
        if (vaultFile == null || !vaultFile.isFile()) {
            return
        }
        // AtomicFiles.readText(File, String) reads UTF-8 file text safely
        String raw = AtomicFiles.readText(vaultFile, '')
        if (!raw.trim()) {
            return
        }
        // JsonSlurper.parseText parses a JSON string into Groovy Maps/Lists
        Object parsed = new JsonSlurper().parseText(raw)
        if (!(parsed instanceof Map)) {
            throw new IllegalStateException('Provider secrets vault file is malformed.')
        }
        Object storedKeys = ((Map) parsed).get('keys')
        if (storedKeys instanceof Map) {
            ((Map) storedKeys).each { Object k, Object v ->
                String connId = k?.toString()
                String secret = v?.toString()
                if (connId && secret) {
                    keysByConnection[connId] = secret
                }
            }
        }
        // AtomicFiles.restrictToOwner tightens OS permissions on existing vault file at startup
        AtomicFiles.restrictToOwner(vaultFile.toPath(), false)
    }

    /**
     * Persists the in-memory credential map atomically with owner-only permissions.
     * Inputs: next vault contents (caller holds monitor lock).
     * Output: void.
     */
    private void persistToDisk(Map<String, String> next) {
        Map payload = [
            version: 1,
            keys: next
        ]
        // JsonOutput.prettyPrint(JsonOutput.toJson(Object)) serializes a Map into formatted JSON
        String jsonText = JsonOutput.prettyPrint(JsonOutput.toJson(payload)) + '\n'
        // AtomicFiles.writeAtomic writes temp file, sets owner-only ACL/0600, and atomically renames
        AtomicFiles.writeAtomic(vaultFile, jsonText, true)
        keysByConnection.clear()
        keysByConnection.putAll(next)
    }

    /**
     * Checks whether a non-empty API key is stored for a given provider connection ID.
     * Inputs: connectionId (String connection identifier).
     * Output: boolean true if an API key exists for connectionId; false otherwise.
     */
    synchronized boolean hasKey(String connectionId) {
        if (!connectionId) {
            return false
        }
        String val = keysByConnection.get(connectionId)
        return val != null && !val.isEmpty()
    }

    /**
     * Retrieves the raw API key for outbound HTTP gateway authentication (never exposed to views).
     * Inputs: connectionId (String connection identifier).
     * Output: String API key, or empty string when unset.
     */
    synchronized String getKey(String connectionId) {
        if (!connectionId) {
            return ''
        }
        return keysByConnection.get(connectionId) ?: ''
    }

    /**
     * Validates and stores an API key for a provider connection atomically on disk.
     * Inputs: connectionId (String valid entity ID), apiKey (String raw secret).
     * Output: void; throws ValidationException if connectionId or apiKey contains invalid control characters.
     */
    synchronized void putKey(String connectionId, String apiKey) {
        // Ids.isValidId(String) validates URL/filename-safe entity primary keys
        if (!Ids.isValidId(connectionId)) {
            throw new ValidationException("Invalid connection ID: ${connectionId}")
        }
        String trimmed = (apiKey ?: '').trim()
        if (!trimmed) {
            removeKey(connectionId)
            return
        }
        if (trimmed.length() > 4096 || trimmed.contains('\r') || trimmed.contains('\n')) {
            throw new ValidationException('The API key contains invalid newline characters or exceeds 4096 bytes.')
        }
        Map next = new LinkedHashMap(keysByConnection)
        next[connectionId] = trimmed
        persistToDisk(next)
    }

    /**
     * Deletes any stored API key for a provider connection and persists the updated vault.
     * Inputs: connectionId (String connection identifier).
     * Output: void.
     */
    synchronized void removeKey(String connectionId) {
        if (!connectionId) {
            return
        }
        if (keysByConnection.containsKey(connectionId)) {
            Map next = new LinkedHashMap(keysByConnection)
            next.remove(connectionId)
            persistToDisk(next)
        }
    }

    /**
     * Returns a snapshot list of active raw secrets exclusively for log/message redaction via Redactor.
     * Inputs: none.
     * Output: Immutable List<String> of active stored keys.
     */
    synchronized List<String> allSecretsForRedaction() {
        return new ArrayList<String>(keysByConnection.values()).asImmutable()
    }
}
