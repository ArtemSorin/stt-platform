package ru.sttplatform.diarization.nemotron;

import java.util.List;

/** Stateful Nemotron stream. Every interview opens its own instance. */
public interface DiarizationStream extends AutoCloseable {
    void push(float[] samples);
    void finish();
    double processedSeconds();
    List<NemotronStream.Segment> segments();
    @Override void close();
}
