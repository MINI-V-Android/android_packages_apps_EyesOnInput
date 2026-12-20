package org.eyeson.inputbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.database.sqlite.SQLiteException;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.miniv.ai.EyesOnDetectionResult;
import org.json.JSONException;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.eyeson.inputbridge.EyesOnChatView.button;
import static org.eyeson.inputbridge.EyesOnChatView.dp;
import static org.eyeson.inputbridge.EyesOnChatView.line;
import static org.eyeson.inputbridge.EyesOnChatView.outlined;
import static org.eyeson.inputbridge.EyesOnChatView.text;

public final class PreviewActivity extends Activity {
    private EditText address;
    private TextView status;
    private ImageView preview;
    private volatile Thread worker;
    private volatile Thread queryWorker;
    private volatile HttpJpegSource.Frame latestFrame;
    private EyesOnChatView chat;
    private EyesOnChatView.Palette colors;
    private EyesOnChatStore chatStore;
    private AlertDialog details;
    private final ExecutorService chatReader = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "EyesOn chat history"));
    private final AtomicBoolean rendering = new AtomicBoolean();

    @Override
    public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        colors = new EyesOnChatView.Palette();
        chatStore = EyesOnChatStore.get(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(colors.background);
        column.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });

        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(dp(this, 17), dp(this, 9), dp(this, 16), dp(this, 9));
        TextView title = text(this, "EyesOn", 31, colors.fg);
        title.setTypeface(Typeface.create(Typeface.DEFAULT, 800, false));
        heading.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button camera = button(this, "Camera", colors.surface, colors.fg);
        heading.addView(camera, new LinearLayout.LayoutParams(dp(this, 108), dp(this, 48)));
        column.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        column.addView(line(this, colors.rule), new LinearLayout.LayoutParams(-1, dp(this, 1)));

        LinearLayout panel = cameraPanel();
        panel.setVisibility(View.GONE);
        column.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        camera.setOnClickListener(view -> {
            boolean show = panel.getVisibility() != View.VISIBLE;
            panel.setVisibility(show ? View.VISIBLE : View.GONE);
            camera.setText(show ? "Hide camera" : "Camera");
        });

        chat = new EyesOnChatView(this, colors, this::ask, this::showEvidence);
        column.addView(chat, new LinearLayout.LayoutParams(-1, 0, 1));
        column.setFocusableInTouchMode(true);
        setContentView(column);
        column.post(() -> {
            WindowInsetsController bars = column.getWindowInsetsController();
            if (bars != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                bars.setSystemBarsAppearance(mask, mask);
            }
        });
        column.requestFocus();
        chatReader.execute(() -> {
            List<EyesOnChatStore.Turn> history;
            try {
                history = chatStore.turns();
            } catch (SQLiteException error) {
                Log.e("EyesOnInput", "Could not load chat history", error);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    chat.load(List.of());
                    chat.showNotice("Chat history is unavailable.");
                });
                return;
            }
            runOnUiThread(() -> {
                if (!isDestroyed()) chat.load(history);
            });
        });
    }

    private LinearLayout cameraPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(this, 12), dp(this, 5), dp(this, 12), dp(this, 9));
        panel.setBackgroundColor(colors.surface);
        address = new EditText(this);
        address.setHint("http://Mac-Wi-Fi-IP:8765");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setSingleLine();
        address.setTextSize(14);
        address.setTextColor(colors.fg);
        address.setHintTextColor(colors.dim);
        address.setPadding(dp(this, 11), 0, dp(this, 11), 0);
        address.setBackground(outlined(this, colors.field, 10));
        address.setText(getPreferences(MODE_PRIVATE).getString("address", ""));
        panel.addView(address, new LinearLayout.LayoutParams(-1, dp(this, 43)));

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        Button connect = button(this, "Connect", colors.accent, colors.accentText);
        connect.setOnClickListener(view -> connect());
        controls.addView(connect, new LinearLayout.LayoutParams(-2, dp(this, 45)));
        Button stop = button(this, "Stop", colors.field, colors.fg);
        stop.setOnClickListener(view -> stop());
        LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(-2, dp(this, 45));
        stopParams.leftMargin = dp(this, 7);
        controls.addView(stop, stopParams);
        LinearLayout.LayoutParams controlParams = new LinearLayout.LayoutParams(-1, -2);
        controlParams.topMargin = dp(this, 5);
        panel.addView(controls, controlParams);

        status = text(this, "Enter the camera server address", 12, colors.dim);
        panel.addView(status, new LinearLayout.LayoutParams(-1, -2));
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setContentDescription("Latest camera frame");
        preview.setBackgroundColor(colors.accent);
        panel.addView(preview, new LinearLayout.LayoutParams(-1, dp(this, 132)));
        return panel;
    }

    private void connect() {
        stop();
        String url = address.getText().toString().trim();
        final HttpJpegSource source;
        try {
            source = new HttpJpegSource(url);
        } catch (Exception error) {
            status.setText("Enter a camera base URL such as http://192.168.1.20:8765");
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putString("address", url).apply();
        status.setText("Connecting…");
        worker = new Thread(() -> poll(source), "EyesOn camera polling");
        worker.start();
    }

    private void poll(HttpJpegSource source) {
        Thread active = Thread.currentThread();
        EpisodeDiskWriter writer = new EpisodeDiskWriter(new EpisodeArchive(getFilesDir()));
        EpisodeIndex episodes = new EpisodeIndex(writer);
        EyesOnDetectorClient detector = new EyesOnDetectorClient();
        try {
            poll(source, active, detector, episodes);
        } finally {
            try {
                episodes.finish("stopped");
            } catch (IOException error) {
                android.util.Log.e("EyesOnInput", "Could not close episodes", error);
            }
        }
    }

    private void poll(HttpJpegSource source, Thread active, EyesOnDetectorClient detector,
            EpisodeIndex episodes) {
        long previousNs = 0;
        long previousId = 0;
        long skipped = 0;
        String previousStream = "";
        while (!active.isInterrupted()) {
            long started = SystemClock.elapsedRealtime();
            long intervalMs = 100;
            try {
                HttpJpegSource.Frame frame = source.poll();
                if (frame != null) {
                    if (!previousStream.equals(frame.streamId)) {
                        previousNs = 0;
                        previousId = 0;
                        skipped = 0;
                        previousStream = frame.streamId;
                    }
                    if (previousId > 0 && frame.frameId > previousId) {
                        skipped += frame.frameId - previousId - 1;
                    }
                    double gapMs = previousNs > 0 ? (frame.receivedNs - previousNs) / 1e6 : 0;
                    previousNs = frame.receivedNs;
                    previousId = frame.frameId;
                    byte[] jpeg = frame.jpeg;
                    if (rendering.compareAndSet(false, true)) {
                        try {
                            BitmapFactory.Options bounds = new BitmapFactory.Options();
                            bounds.inJustDecodeBounds = true;
                            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
                            if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                                    || (long) bounds.outWidth * bounds.outHeight > 2_100_000) {
                                throw new IOException("JPEG dimensions are invalid or too large");
                            }
                            Bitmap image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                            if (image == null) {
                                throw new IOException("JPEG decode failed");
                            }
                            if (worker == active) latestFrame = frame;
                            String inference = detect(detector, episodes, frame, image);
                            String message = String.format(Locale.ROOT,
                                    "%dx%d  |  frame %d  |  receive gap %.0f ms  |  skipped %d%n%s",
                                    image.getWidth(), image.getHeight(), frame.frameId, gapMs, skipped,
                                    inference);
                            runOnUiThread(() -> {
                                rendering.set(false);
                                if (worker == active) {
                                    preview.setImageBitmap(image);
                                    status.setText(message);
                                } else {
                                    image.recycle();
                                }
                            });
                        } catch (IOException error) {
                            rendering.set(false);
                            throw error;
                        }
                    }
                }
            } catch (IOException error) {
                intervalMs = 500;
                runOnUiThread(() -> {
                    if (worker == active) {
                        preview.setImageDrawable(null);
                        status.setText("Retrying · " + error.getMessage());
                    }
                });
            }
            try {
                Thread.sleep(Math.max(0, started + intervalMs - SystemClock.elapsedRealtime()));
            } catch (InterruptedException stopped) {
                return;
            }
        }
    }

    private String detect(EyesOnDetectorClient detector, EpisodeIndex episodes,
            HttpJpegSource.Frame frame, Bitmap image) {
        try {
            EyesOnDetectionResult result = detector.detect(frame, image);
            if (result == null || result.status == 2) return "Vendor CNN unavailable";
            if (result.status == 1) return "Vendor CNN busy";
            float[] boxes = result.boxes;
            if (boxes == null || !frame.streamId.equals(result.streamId)
                    || frame.frameId != result.frameId) {
                return "Vendor CNN returned an invalid frame";
            }
            episodes.update(frame, boxes);
            return String.format(Locale.ROOT, "HTP %.1f ms  |  %d boxes  |  episodes %d  |  closed %d",
                    result.inferenceNs / 1e6, boxes.length / 6,
                    episodes.startedCount(), episodes.finishedCount());
        } catch (IOException | IllegalArgumentException | SecurityException error) {
            android.util.Log.w("EyesOnInput", "Could not index frame " + frame.frameId, error);
            return "EyesOn indexing unavailable";
        }
    }

    private void ask(String question, EyesOnChatView.Entry replyTo) {
        if (queryWorker != null) return;
        if (question.isEmpty()) {
            chat.showNotice("Enter a question.");
            return;
        }
        HttpJpegSource.Frame current = worker == null ? null : latestFrame;
        if (replyTo != null && current == null) {
            chat.showNotice("Connect the camera to reply with the current frame.");
            return;
        }
        EyesOnChatView.Entry entry = chat.begin(question, replyTo);
        EyesOnQuery.ReplyContext context = replyTo == null ? null
                : new EyesOnQuery.ReplyContext(replyTo.question, replyTo.answer);
        long replyId = replyTo == null ? 0 : replyTo.id;
        queryWorker = new Thread(() -> {
            Thread active = Thread.currentThread();
            StringBuffer answer = new StringBuffer();
            EyesOnQuery.Trace trace = null;
            String error = null;
            try {
                trace = new EyesOnQuery(getFilesDir()).answer(question, current, context,
                        state -> queryUpdate(active, () -> chat.status(entry, state)), token -> {
                            answer.append(token);
                            queryUpdate(active, () -> chat.append(entry, token));
                        });
                if (answer.toString().isBlank()) error = "No answer was returned.";
            } catch (IOException | JSONException | RemoteException | IllegalArgumentException
                    | SecurityException failure) {
                error = failure.getMessage() == null ? "Could not answer this question." : failure.getMessage();
            } catch (InterruptedException cancelled) {
                error = "Question cancelled.";
            }
            String completed = answer.toString();
            long id = 0;
            try {
                id = chatStore.save(replyId, question, completed, error, trace);
            } catch (SQLiteException storageError) {
                Log.e("EyesOnInput", "Could not save chat evidence", storageError);
            }
            long savedId = id;
            String finalError = error;
            EyesOnQuery.Trace finalTrace = trace;
            queryUpdate(active, () -> {
                queryWorker = null;
                chat.complete(entry, savedId, completed, finalError, finalTrace);
                if (savedId == 0) chat.showNotice("This message could not be saved to chat history.");
            });
        }, "EyesOn question");
        queryWorker.start();
    }

    private void queryUpdate(Thread active, Runnable update) {
        runOnUiThread(() -> {
            if (!isDestroyed() && queryWorker == active) update.run();
        });
    }

    private void showEvidence(EyesOnChatView.Entry entry) {
        if (entry.unsavedTrace != null) {
            showDetails(entry.unsavedTrace);
            return;
        }
        chatReader.execute(() -> {
            try {
                EyesOnQuery.Trace trace = chatStore.trace(entry.id);
                runOnUiThread(() -> showDetails(trace));
            } catch (SQLiteException error) {
                Log.e("EyesOnInput", "Could not read chat evidence", error);
                runOnUiThread(() -> {
                    if (!isDestroyed()) chat.showNotice("Evidence could not be loaded.");
                });
            }
        });
    }

    private void showDetails(EyesOnQuery.Trace trace) {
        if (isDestroyed() || isFinishing() || details != null && details.isShowing()) return;
        if (trace != null) details = EyesOnEvidenceDialog.show(this, colors, trace);
        else chat.showNotice("Evidence could not be loaded.");
    }

    private void stop() {
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        latestFrame = null;
        preview.setImageDrawable(null);
        status.setText("Stopped");
    }

    @Override
    protected void onStop() {
        stop();
        if (queryWorker != null) queryWorker.interrupt();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (details != null) details.dismiss();
        chatReader.shutdownNow();
        super.onDestroy();
    }
}
