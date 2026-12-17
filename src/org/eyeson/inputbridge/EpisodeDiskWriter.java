package org.eyeson.inputbridge;

import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Writes bounded, coalesced episode updates off the camera polling thread. */
final class EpisodeDiskWriter implements EpisodeIndex.Sink {
    private static final String TAG = "EyesOnArchive";
    private static final int QUEUE_CAPACITY = 16;
    private static final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE_CAPACITY),
            task -> new Thread(task, "EyesOn episode storage"));

    static {
        executor.allowCoreThreadTimeOut(true);
    }

    private final EpisodeArchive archive;

    EpisodeDiskWriter(EpisodeArchive archive) {
        this.archive = archive;
    }

    @Override
    public void save(EpisodeIndex.Episode episode, EpisodeIndex.Observation confirmation,
            String reason) {
        File folder = archive.folderFor(episode);
        boolean closed = EpisodeArchive.isClosed(reason);
        archive.updateActive(folder, closed);
        Write write = new Write(archive, folder, new EpisodeIndex.Episode(episode),
                confirmation, reason, closed);
        var pending = executor.getQueue();
        // Each update contains all representative frames, so it supersedes a queued one.
        pending.removeIf(task -> ((Write) task).folder().equals(folder));
        try {
            executor.execute(write);
            return;
        } catch (RejectedExecutionException full) {
            if (closed) {
                for (Runnable task : pending) {
                    if (!((Write) task).closed() && pending.remove(task)) {
                        Log.w(TAG, "Queue full, dropped an intermediate episode update");
                        break;
                    }
                }
                try {
                    executor.execute(write);
                    return;
                } catch (RejectedExecutionException stillFull) {
                    // All queued updates may be final records.
                }
            }
            Log.w(TAG, "Queue full, dropped episode update: " + reason);
        }
    }

    private record Write(EpisodeArchive archive, File folder, EpisodeIndex.Episode episode,
            EpisodeIndex.Observation confirmation, String reason, boolean closed) implements Runnable {
        @Override
        public void run() {
            try {
                archive.writeEpisode(folder, episode, confirmation, reason);
            } catch (IOException error) {
                Log.e(TAG, "Could not save episode " + folder.getName(), error);
            }
        }
    }
}
