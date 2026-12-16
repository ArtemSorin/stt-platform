package ru.sttplatform.gateway.session;

import ru.sttplatform.common.json.Json;

import java.util.List;
import java.util.Map;

/** A WebSocket close is not proof of audio coverage. Only the ordered upstream EOF commit is. */
final class SystemLiveCoverage {
    private long acknowledgedSamples = -1;
    private boolean eofRequested;
    private boolean invalid;

    synchronized void invalidate() { invalid = true; }

    synchronized void requestEof() { eofRequested = true; }

    synchronized void acknowledge(long samples) {
        if (!eofRequested || acknowledgedSamples != -1 || samples < 0) invalid = true;
        else acknowledgedSamples = samples;
    }

    synchronized Map<String, Object> snapshot(long capturedSamples) {
        return Json.map("complete", !invalid && capturedSamples > 0 && acknowledgedSamples == capturedSamples,
                "acknowledgedSamples", acknowledgedSamples, "missing", List.of());
    }
}
