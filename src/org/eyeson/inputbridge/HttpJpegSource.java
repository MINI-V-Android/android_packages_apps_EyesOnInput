package org.eyeson.inputbridge;

import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;

/** One instance per polling worker. Can be reused by the EyesOn app. */
public final class HttpJpegSource {
    private static final int MAX_JPEG_BYTES = 1024 * 1024;
    private final URL frameUrl;
    private String lastEtag;

    public HttpJpegSource(String baseUrl) throws Exception {
        URI uri = new URI(baseUrl.trim());
        if (!"http".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
            throw new IOException("Use the camera base URL, e.g. http://192.168.1.20:8765");
        }
        frameUrl = uri.resolve("/frame.jpg").toURL();
    }

    /** Returns null when the current frame is unchanged. */
    public Frame poll() throws IOException {
        HttpURLConnection request = (HttpURLConnection) frameUrl.openConnection(Proxy.NO_PROXY);
        try {
            request.setConnectTimeout(1500);
            request.setReadTimeout(2000);
            request.setUseCaches(false);
            request.setInstanceFollowRedirects(false);
            request.setRequestProperty("Accept", "image/jpeg");
            if (lastEtag != null) {
                request.setRequestProperty("If-None-Match", lastEtag);
            }

            int status = request.getResponseCode();
            if (status == HttpURLConnection.HTTP_NOT_MODIFIED && lastEtag != null) {
                return null;
            }
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("Camera returned HTTP " + status);
            }
            int length = request.getContentLength();
            if (!"image/jpeg".equalsIgnoreCase(request.getContentType())
                    || length < 4 || length > MAX_JPEG_BYTES) {
                throw new IOException("Invalid JPEG Content-Type or Content-Length");
            }
            String streamId = request.getHeaderField("X-EyesOn-Stream-Id");
            long frameId = positiveHeader(request, "X-EyesOn-Frame-Id");
            long readyUs = positiveHeader(request, "X-EyesOn-Frame-Time-Us");
            String etag = request.getHeaderField("ETag");
            if (streamId == null || !streamId.matches("[0-9a-f]{32}")
                    || !("\"" + streamId + "-" + frameId + "\"").equals(etag)) {
                throw new IOException("Invalid EyesOn stream ID or ETag");
            }

            byte[] jpeg;
            try (InputStream input = request.getInputStream()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream(length);
                byte[] chunk = new byte[8192];
                int count;
                while ((count = input.read(chunk)) != -1) {
                    if (output.size() + count > length) {
                        throw new IOException("JPEG body exceeds Content-Length");
                    }
                    output.write(chunk, 0, count);
                }
                jpeg = output.toByteArray();
            }
            if (jpeg.length != length || jpeg[0] != (byte) 0xff || jpeg[1] != (byte) 0xd8
                    || jpeg[length - 2] != (byte) 0xff || jpeg[length - 1] != (byte) 0xd9) {
                throw new IOException("Incomplete JPEG frame");
            }
            lastEtag = etag;
            return new Frame(streamId, frameId, readyUs, SystemClock.elapsedRealtimeNanos(), jpeg);
        } finally {
            request.disconnect();
        }
    }

    private static long positiveHeader(HttpURLConnection request, String name) throws IOException {
        try {
            long value = Long.parseLong(request.getHeaderField(name));
            if (value > 0) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // A missing or malformed header is a protocol error.
        }
        throw new IOException("Invalid " + name);
    }

    public static final class Frame {
        public final String streamId;
        public final long frameId;
        public final long sourceReadyUs;
        public final long receivedNs;
        public final long receivedWallMs;
        public final byte[] jpeg;

        Frame(String streamId, long frameId, long sourceReadyUs, long receivedNs, byte[] jpeg) {
            this.streamId = streamId;
            this.frameId = frameId;
            this.sourceReadyUs = sourceReadyUs;
            this.receivedNs = receivedNs;
            this.receivedWallMs = System.currentTimeMillis();
            this.jpeg = jpeg;
        }
    }
}
