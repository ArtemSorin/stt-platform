package ru.sttplatform.diarization.session;

import org.junit.jupiter.api.Test;
import ru.sttplatform.diarization.audio.AudioChunk;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiarizationAudioQueueTest {
    @Test
    void overflow_disables_only_diarization_and_counts_every_skipped_frame() throws Exception {
        var queue = new DiarizationAudioQueue(1);
        AudioChunk accepted = new AudioChunk(0, 0, new float[]{.1f, .2f}, 1);
        AudioChunk overflow = new AudioChunk(1, 2, new float[]{.3f, .4f, .5f}, 2);
        AudioChunk afterOverflow = new AudioChunk(2, 2, new float[]{.6f}, 3);

        assertEquals(DiarizationAudioQueue.Admission.ACCEPTED, queue.offer(accepted));
        assertEquals(DiarizationAudioQueue.Admission.OVERFLOW, queue.offer(overflow));
        assertEquals(DiarizationAudioQueue.Admission.DISCARDED, queue.offer(afterOverflow));

        var capture = queue.snapshot();
        assertEquals(2, capture.acceptedSamples());
        assertEquals(4, capture.droppedSamples());
        assertEquals(2, capture.droppedChunks());
        assertEquals(1, capture.overflowCount());
        assertEquals(1, capture.maxDepth());
        assertEquals(1, queue.capacity());
        assertEquals(0, queue.poll(0, TimeUnit.MILLISECONDS).index());
    }

    @Test
    void queue_holds_a_39_second_pause_below_the_80_percent_limit_and_recovers() throws Exception {
        int capacity = 320;
        int frameSamples = 2560;
        long interval = TimeUnit.MILLISECONDS.toNanos(160);
        long base = TimeUnit.SECONDS.toNanos(1);
        var queue = new DiarizationAudioQueue(capacity);

        for (int i = 0; i < 245; i++) {
            assertEquals(DiarizationAudioQueue.Admission.ACCEPTED,
                    queue.offer(new AudioChunk(i, (long) i * frameSamples, new float[frameSamples], base + i * interval)));
        }
        var peak = queue.snapshot(base + TimeUnit.MILLISECONDS.toNanos(39_200));
        assertEquals(245, peak.maxDepth());
        assertEquals(39_200, peak.oldestAgeMs());
        assertTrue(peak.maxDepth() <= (int) (capacity * .8), "39,2 с должны занимать не более 80% очереди");
        assertEquals(0, peak.overflowCount());

        long recoveryStart = base + TimeUnit.MILLISECONDS.toNanos(39_200);
        for (int i = 0; i < 245; i++) {
            assertEquals(DiarizationAudioQueue.Admission.ACCEPTED,
                    queue.offer(new AudioChunk(245 + i, (long) (245 + i) * frameSamples,
                            new float[frameSamples], recoveryStart + i * interval)));
            queue.poll(0, TimeUnit.MILLISECONDS);
            queue.poll(0, TimeUnit.MILLISECONDS);
        }
        assertTrue(queue.isEmpty(), "двукратная скорость потребления должна восстановить штатную глубину");
        assertEquals(0, queue.snapshot(recoveryStart + TimeUnit.SECONDS.toNanos(40)).oldestAgeMs());
    }

    @Test
    void sustained_slow_consumer_fills_the_limit_then_reports_one_overflow() throws Exception {
        int capacity = 320;
        var queue = new DiarizationAudioQueue(capacity);
        int overflowAt = -1;
        // Потребитель успевает обработать один кадр на два поступивших: очередь растёт линейно.
        for (int i = 0; i <= capacity * 2; i++) {
            var admission = queue.offer(new AudioChunk(i, (long) i * 2560, new float[2560],
                    TimeUnit.MILLISECONDS.toNanos((long) i * 160)));
            if (admission == DiarizationAudioQueue.Admission.OVERFLOW) {
                overflowAt = i;
                break;
            }
            assertEquals(DiarizationAudioQueue.Admission.ACCEPTED, admission);
            if (i % 2 == 1) assertTrue(queue.poll(0, TimeUnit.MILLISECONDS) != null);
        }

        assertEquals(capacity * 2 - 1, overflowAt);
        assertEquals(DiarizationAudioQueue.Admission.DISCARDED,
                queue.offer(new AudioChunk(overflowAt + 1, (long) (overflowAt + 1) * 2560,
                        new float[2560], TimeUnit.MILLISECONDS.toNanos((long) (overflowAt + 1) * 160))));
        var metrics = queue.snapshot(TimeUnit.MILLISECONDS.toNanos((long) overflowAt * 160));
        assertEquals(capacity, metrics.maxDepth());
        assertEquals(1, metrics.overflowCount());
        assertEquals(2, metrics.droppedChunks());
        assertEquals(51_200, metrics.oldestAgeMs());
    }
}
