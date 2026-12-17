package org.eyeson.inputbridge;

import java.io.IOException;

/** Class-level episodes use successful, consecutive source frames. */
final class EpisodeIndex {
    private static final int[] CLASSES = {0, 39, 41, 67};
    private static final int ENTER_FRAMES = 3;
    private static final int EXIT_FRAMES = 10;
    private static final float CONFIDENCE = 0.50f;

    interface Sink {
        void save(Episode episode, Observation confirmation, String reason) throws IOException;
    }

    static final class Observation {
        final String streamId;
        final long frameId;
        final long sourceReadyUs;
        final long receivedNs;
        final long receivedWallMs;

        Observation(HttpJpegSource.Frame frame) {
            streamId = frame.streamId;
            frameId = frame.frameId;
            sourceReadyUs = frame.sourceReadyUs;
            receivedNs = frame.receivedNs;
            receivedWallMs = frame.receivedWallMs;
        }
    }

    static final class Evidence {
        final Observation observation;
        final byte[] jpeg;
        final float[] box;

        Evidence(Observation observation, byte[] jpeg, float[] boxes, int offset) {
            this.observation = observation;
            this.jpeg = jpeg;
            box = java.util.Arrays.copyOfRange(boxes, offset, offset + 6);
        }
    }

    static final class Episode {
        final int classId;
        final Evidence entry;
        final Observation entryConfirmed;
        Evidence best;
        Evidence lastSeen;
        long missingFrames;

        Episode(int classId, Evidence entry, Evidence best, Evidence lastSeen) {
            this.classId = classId;
            this.entry = entry;
            this.best = best;
            this.entryConfirmed = lastSeen.observation;
            this.lastSeen = lastSeen;
        }

        // Observations and evidence buffers are shared read-only with the disk writer.
        Episode(Episode source) {
            classId = source.classId;
            entry = source.entry;
            entryConfirmed = source.entryConfirmed;
            best = source.best;
            lastSeen = source.lastSeen;
            missingFrames = source.missingFrames;
        }
    }

    private static final class ClassState {
        int present;
        int absent;
        Evidence first;
        Evidence bestCandidate;
        Episode active;

        void resetCandidate() {
            first = null;
            bestCandidate = null;
            present = 0;
        }
    }

    private final Sink sink;
    private final ClassState[] states = new ClassState[CLASSES.length];
    private Observation previous;
    private int started;
    private int finished;

    EpisodeIndex(Sink sink) {
        this.sink = sink;
        for (int i = 0; i < states.length; i++) states[i] = new ClassState();
    }

    int startedCount() {
        return started;
    }

    int finishedCount() {
        return finished;
    }

    void update(HttpJpegSource.Frame frame, float[] boxes) throws IOException {
        if (boxes.length % 6 != 0) throw new IOException("Malformed detector result");
        Observation current = new Observation(frame);
        if (previous != null && !previous.streamId.equals(current.streamId)) finish("stream_changed");
        if (previous != null && current.frameId <= previous.frameId) return;

        long missing = previous == null ? 0 : current.frameId - previous.frameId - 1;
        previous = current;
        for (int i = 0; i < states.length; i++) {
            ClassState state = states[i];
            if (missing > 0) {
                state.resetCandidate();
                state.absent = 0;
                if (state.active != null) state.active.missingFrames += missing;
            }
            int offset = bestBox(boxes, CLASSES[i]);
            if (offset < 0) {
                state.resetCandidate();
                if (state.active != null && ++state.absent >= EXIT_FRAMES) {
                    sink.save(state.active, current, "absent");
                    state.active = null;
                    state.absent = 0;
                    finished++;
                }
                continue;
            }

            state.absent = 0;
            if (state.active != null) {
                state.active.lastSeen = new Evidence(current, frame.jpeg, boxes, offset);
                if (boxes[offset + 1] > state.active.best.box[1]) {
                    state.active.best = new Evidence(current, frame.jpeg, boxes, offset);
                    sink.save(state.active, current, "best");
                }
                continue;
            }

            if (state.first == null) {
                state.first = new Evidence(current, frame.jpeg, boxes, offset);
                state.bestCandidate = state.first;
            } else if (boxes[offset + 1] > state.bestCandidate.box[1]) {
                state.bestCandidate = new Evidence(current, frame.jpeg, boxes, offset);
            }
            if (++state.present >= ENTER_FRAMES) {
                Episode entry = new Episode(CLASSES[i], state.first, state.bestCandidate,
                        new Evidence(current, frame.jpeg, boxes, offset));
                sink.save(entry, current, "entry");
                state.active = entry;
                state.resetCandidate();
                started++;
            }
        }
    }

    void finish(String reason) throws IOException {
        for (ClassState state : states) {
            if (state.active != null) {
                sink.save(state.active, previous, reason);
                state.active = null;
                finished++;
            }
            state.resetCandidate();
            state.absent = 0;
        }
        previous = null;
    }

    private static int bestBox(float[] boxes, int classId) {
        int best = -1;
        for (int offset = 0; offset < boxes.length; offset += 6) {
            float confidence = boxes[offset + 1];
            if (boxes[offset] == classId && confidence >= CONFIDENCE
                    && (best < 0 || confidence > boxes[best + 1])) {
                best = offset;
            }
        }
        return best;
    }
}
