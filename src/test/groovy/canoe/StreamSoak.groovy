/*
 * File: src/test/groovy/canoe/StreamSoak.groovy
 * Purpose: Exercise a sustained stream in a separate, heap-limited test process.
 */
package canoe

import canoe.providers.SseLineReader
import canoe.providers.StreamControl
import groovy.transform.CompileStatic

@CompileStatic
class StreamSoak {
    static void main(String[] args) {
        String payload = '0123456789abcdef' * 4
        byte[] batch = (('data: ' + payload + '\n\n') * 1000).getBytes('UTF-8')
        List<InputStream> sequence = []
        for (int i = 0; i < 5000; i++) sequence.add(new ByteArrayInputStream(batch))
        sequence.add(new ByteArrayInputStream('data: end\n\n'.getBytes('UTF-8')))
        int count = 0
        def input = new SequenceInputStream(Collections.enumeration(sequence))
        boolean terminal = SseLineReader.readEvents(input, new StreamControl()) { String event, String text ->
            if (text == 'end') return true
            if (text != payload) throw new IllegalStateException('Corrupt stream payload')
            count++
            return false
        }
        if (!terminal || count != 5000000) throw new IllegalStateException("Received $count events")
        long size = batch.length * 5000L
        long heap = Runtime.runtime.maxMemory()
        println "Read $count events from $size bytes with a $heap byte heap."
    }
}
