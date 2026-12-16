package org.eyeson.inputbridge;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PreviewActivity extends Activity {
    private EditText address;
    private TextView status;
    private ImageView preview;
    private volatile Thread worker;
    private final AtomicBoolean rendering = new AtomicBoolean();

    @Override
    public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        column.setPadding(padding, padding, padding, padding);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            column.setOnApplyWindowInsetsListener((view, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(padding + bars.left, padding + bars.top,
                        padding + bars.right, padding + bars.bottom);
                return windowInsets;
            });
        }

        address = new EditText(this);
        address.setHint("http://Mac-Wi-Fi-IP:8765");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setSingleLine();
        address.setText(getPreferences(MODE_PRIVATE).getString("address", ""));
        column.addView(address);

        LinearLayout buttons = new LinearLayout(this);
        Button connect = new Button(this);
        connect.setText("Connect");
        connect.setOnClickListener(view -> connect());
        buttons.addView(connect);
        Button stop = new Button(this);
        stop.setText("Stop");
        stop.setOnClickListener(view -> stop());
        buttons.addView(stop);
        column.addView(buttons);

        status = new TextView(this);
        status.setText("Enter the camera server address");
        column.addView(status);
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setContentDescription("Latest camera frame");
        column.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(column);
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
        EpisodeIndex episodes = new EpisodeIndex(new EpisodeArchive(getFilesDir()));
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
            Bundle result = detector.detect(frame, image);
            if (result == null || result.getInt("status", 2) == 2) return "Vendor CNN unavailable";
            if (result.getInt("status") == 1) return "Vendor CNN busy";
            float[] boxes = result.getFloatArray("boxes");
            if (boxes == null || !frame.streamId.equals(result.getString("stream_id"))
                    || frame.frameId != result.getLong("frame_id")) {
                return "Vendor CNN returned an invalid frame";
            }
            episodes.update(frame, boxes);
            return String.format(Locale.ROOT, "HTP %.1f ms  |  %d boxes  |  episodes %d  |  closed %d",
                    result.getLong("inference_ns") / 1e6, boxes.length / 6,
                    episodes.startedCount(), episodes.finishedCount());
        } catch (IOException | IllegalArgumentException | SecurityException error) {
            android.util.Log.w("EyesOnInput", "Could not index frame " + frame.frameId, error);
            return "EyesOn indexing unavailable";
        }
    }

    private void stop() {
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        preview.setImageDrawable(null);
        status.setText("Stopped");
    }

    @Override
    protected void onStop() {
        stop();
        super.onStop();
    }
}
