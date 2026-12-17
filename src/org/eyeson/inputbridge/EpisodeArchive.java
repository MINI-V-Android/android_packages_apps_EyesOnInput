package org.eyeson.inputbridge;

import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** App-private JPEG evidence and metadata for retrieval. */
final class EpisodeArchive implements EpisodeIndex.Sink {
    private static final int MAX_INACTIVE_EPISODES = 1_000;
    // Only episodes tracked by the current process are exempt from disk retention.
    private static final Set<File> activeFolders = ConcurrentHashMap.newKeySet();
    private final File root;
    private final String session = UUID.randomUUID().toString();

    EpisodeArchive(File files) {
        root = new File(files, "episodes");
    }

    @Override
    public void save(EpisodeIndex.Episode episode, EpisodeIndex.Observation confirmation,
            String reason) throws IOException {
        File folder = folderFor(episode);
        updateActive(folder, isClosed(reason));
        writeEpisode(folder, episode, confirmation, reason);
    }

    File folderFor(EpisodeIndex.Episode episode) {
        return new File(root, session + "-" + episode.classId + "-"
                + episode.entry.observation.streamId + "-" + episode.entry.observation.frameId);
    }

    static boolean isClosed(String reason) {
        return !("entry".equals(reason) || "best".equals(reason));
    }

    void updateActive(File folder, boolean closed) {
        if (closed) {
            activeFolders.remove(folder);
        } else {
            activeFolders.add(folder);
        }
    }

    void writeEpisode(File folder, EpisodeIndex.Episode episode,
            EpisodeIndex.Observation confirmation, String reason) throws IOException {
        synchronized (EpisodeArchive.class) {
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new IOException("Cannot create EyesOn episode directory");
            }

            String entryName = "entry.jpg";
            String bestName = episode.best == episode.entry
                    ? entryName : "best-" + episode.best.observation.frameId + ".jpg";
            writeEvidence(folder, entryName, episode.entry.jpeg);
            if (!entryName.equals(bestName)) writeEvidence(folder, bestName, episode.best.jpeg);
            long lastFrame = episode.lastSeen.observation.frameId;
            String lastName;
            if (lastFrame == episode.entry.observation.frameId) {
                lastName = entryName;
            } else if (lastFrame == episode.best.observation.frameId) {
                lastName = bestName;
            } else {
                lastName = "last-" + lastFrame + ".jpg";
                writeEvidence(folder, lastName, episode.lastSeen.jpeg);
            }
            boolean closed = isClosed(reason);

            try {
                JSONObject record = new JSONObject();
                record.put("class_id", episode.classId);
                record.put("entry", evidence(episode.entry, entryName));
                record.put("entry_confirmation", frame(episode.entryConfirmed));
                record.put("best", evidence(episode.best, bestName));
                record.put("last_seen", evidence(episode.lastSeen, lastName));
                record.put("confirmation", frame(confirmation));
                record.put("missing_source_frames", episode.missingFrames);
                record.put("state", closed ? "closed" : "active");
                record.put("reason", reason);
                write(new File(folder, "episode.json"),
                        record.toString().getBytes(StandardCharsets.UTF_8));
            } catch (JSONException error) {
                throw new IOException("Invalid episode metadata", error);
            }
            File[] stale = folder.listFiles(file -> (file.getName().startsWith("best-")
                    || file.getName().startsWith("last-"))
                    && !file.getName().equals(bestName) && !file.getName().equals(lastName));
            if (stale != null) {
                for (File file : stale) file.delete();
            }
            folder.setLastModified(System.currentTimeMillis());
            if (closed) prune();
        }
    }

    private void prune() {
        File[] folders = root.listFiles(
                file -> file.isDirectory() && !activeFolders.contains(file));
        if (folders == null || folders.length <= MAX_INACTIVE_EPISODES) return;
        Arrays.sort(folders, Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        for (int i = 0; i < folders.length - MAX_INACTIVE_EPISODES; i++) {
            if (activeFolders.contains(folders[i])) continue;
            File[] files = folders[i].listFiles(File::isFile);
            if (files != null) {
                for (File file : files) file.delete();
                folders[i].delete();
            }
        }
    }

    private static JSONObject evidence(EpisodeIndex.Evidence evidence, String name)
            throws JSONException {
        JSONObject json = frame(evidence.observation);
        JSONArray box = new JSONArray();
        for (int i = 2; i < evidence.box.length; i++) box.put(evidence.box[i]);
        json.put("confidence", evidence.box[1]);
        json.put("bbox_xyxy_640", box);
        json.put("jpeg", name);
        return json;
    }

    private static JSONObject frame(EpisodeIndex.Observation observation) throws JSONException {
        JSONObject json = new JSONObject();
        json.put("stream_id", observation.streamId);
        json.put("frame_id", observation.frameId);
        json.put("source_ready_us", observation.sourceReadyUs);
        json.put("received_ns", observation.receivedNs);
        json.put("received_wall_ms", observation.receivedWallMs);
        return json;
    }

    private static void writeEvidence(File folder, String name, byte[] jpeg) throws IOException {
        File file = new File(folder, name);
        if (!file.isFile()) write(file, jpeg);
    }

    private static void write(File file, byte[] bytes) throws IOException {
        AtomicFile atomic = new AtomicFile(file);
        FileOutputStream output = atomic.startWrite();
        try {
            output.write(bytes);
            atomic.finishWrite(output);
        } catch (IOException error) {
            atomic.failWrite(output);
            throw error;
        }
    }
}
