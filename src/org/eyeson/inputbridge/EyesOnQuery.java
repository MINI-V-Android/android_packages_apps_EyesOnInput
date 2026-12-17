package org.eyeson.inputbridge;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.util.Log;

import com.miniv.ai.EyesOnImage;
import com.miniv.ai.IEyesOnVlmCallback;
import com.miniv.ai.ILLMStreamCallback;
import com.miniv.ai.IMINIVAIService;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class EyesOnQuery {
    private static final String TAG = "EyesOnQuery";
    private static final int MAX_JPEG = 1024 * 1024;
    private static final String ROUTE = "current|latest|earliest|previous";
    private static final long MAX_AGE_SECONDS = 365L * 24 * 60 * 60;
    private static final Pattern SEARCH_KEY = Pattern.compile(
            "(person|bottle|cup|cell_phone|-)\\h*\\|\\h*(" + ROUTE
            + ")\\h*\\|\\h*(" + ROUTE + "|-)\\h*\\|\\h*([0-9]{1,8})");
    private static final Pattern LATEST_DESCRIPTION = Pattern.compile(
            "\\b(?:what did|describe|what colo[u]r was)\\s+(?:the\\s+)?(?:most recent|last)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ADDITIONAL_VIEW = Pattern.compile(
            "\\b(?:compar\\w*|differ\\w*|chang\\w*|both|between|versus|vs|still|than|first"
            + "|earliest|previous|second|now|currently|before and after)\\b", Pattern.CASE_INSENSITIVE);
    private static final String INTENT_PROMPT = """
            Convert a wearable-camera question to one search key. Do not answer the question.
            Output exactly one line: object|first_frame|second_frame|age_seconds
            Object: person, bottle, cup, cell_phone, or - for the whole scene or another object.
            Frame: current for the live view, latest for the newest saved observation,
            earliest for the oldest saved observation, previous for the observation before latest.
            Use one frame unless the question explicitly asks about a change, comparison, or two views.
            A description or attribute of a single observation uses - in the second slot.
            "Most recent", "last seen", and "earlier" together still describe one saved observation: latest.
            A two-view comparison uses two different frames, earlier one first.
            Use age_seconds only for an explicit time window; otherwise output 0.
            Q: What is the person wearing right now?
            Key: person|current|-|0
            Q: What did the most recent cup seen earlier look like?
            Key: cup|latest|-|0
            Q: Compare the first phone I saw with the most recent phone.
            Key: cell_phone|earliest|latest|0
            Q: What did the bottle I saw in the last five minutes look like?
            Key: bottle|latest|-|300
            """;

    private final File episodes;

    EyesOnQuery(File files) {
        episodes = new File(files, "episodes");
    }

    private static final class Evidence {
        final String streamId;
        final long frameId;
        final long time;
        final boolean knownTime;
        final byte[] jpeg;

        Evidence(String streamId, long frameId, long time, boolean knownTime, byte[] jpeg) {
            this.streamId = streamId;
            this.frameId = frameId;
            this.time = time;
            this.knownTime = knownTime;
            this.jpeg = jpeg;
        }

        boolean sameFrame(Evidence other) {
            return frameId == other.frameId && streamId.equals(other.streamId);
        }
    }

    void answer(String question, HttpJpegSource.Frame current, boolean currentOnly,
            Consumer<String> onStatus, Consumer<String> onToken)
            throws IOException, InterruptedException, RemoteException, JSONException {
        IBinder binder = ServiceManager.checkService("miniv_ai");
        if (binder == null) throw new IOException("MINI-V service unavailable");
        IMINIVAIService service = IMINIVAIService.Stub.asInterface(binder);
        String request = UUID.randomUUID().toString().replace("-", "");
        try {
            answer(service, request, question, current, currentOnly, onStatus, onToken);
        } catch (IOException | InterruptedException | RemoteException | JSONException | IllegalArgumentException
                | SecurityException error) {
            Log.w(TAG, "query=" + request + " status=" + error.getClass().getSimpleName());
            throw error;
        }
    }

    private void answer(IMINIVAIService service, String request, String question,
            HttpJpegSource.Frame current, boolean currentOnly,
            Consumer<String> onStatus, Consumer<String> onToken)
            throws IOException, InterruptedException, RemoteException, JSONException {
        long started = SystemClock.elapsedRealtime();
        long now = System.currentTimeMillis();
        onStatus.accept(currentOnly ? "Selecting current frame…" : "Finding evidence…");
        JSONObject intent = currentOnly ? parseSearchKey("-|current|-|0")
                : resolveIntent(service, question, request);
        Log.i(TAG, "query=" + request + " event=search_key key=" + intent);
        List<Evidence> selected = select(intent, current, now);
        Log.i(TAG, "query=" + request + " event=evidence_selected images=" + selected.size()
                + " elapsed_ms=" + (SystemClock.elapsedRealtime() - started));

        EyesOnImage[] images = new EyesOnImage[selected.size()];
        try {
            for (int index = 0; index < selected.size(); index++) {
                Evidence frame = selected.get(index);
                EyesOnImage image = new EyesOnImage();
                image.streamId = frame.streamId;
                image.frameId = frame.frameId;
                image.jpeg = EyesOnDetectorClient.toMemfd("eyeson-jpeg", frame.jpeg);
                images[index] = image;
                Log.i(TAG, "query=" + request + " evidence=" + index + " stream=" + frame.streamId
                        + " frame=" + frame.frameId + " bytes=" + frame.jpeg.length);
            }
            onStatus.accept("Reading " + selected.size() + " frame(s)…");
            stream(service, request, withFrameTimes(question, selected), images, onToken);
            onStatus.accept("Evidence: " + evidenceLabel(selected));
            Log.i(TAG, "query=" + request + " status=ok elapsed_ms="
                    + (SystemClock.elapsedRealtime() - started));
        } finally {
            for (EyesOnImage image : images) if (image != null) image.jpeg.close();
        }
    }

    private static JSONObject resolveIntent(IMINIVAIService service, String question, String request)
            throws RemoteException, IOException, InterruptedException, JSONException {
        long start = SystemClock.elapsedRealtime();
        String prompt = INTENT_PROMPT + "Q: " + JSONObject.quote(question) + "\nKey:";
        String output = requestIntent(service, prompt);
        JSONObject key;
        try {
            key = parseSearchKey(output);
        } catch (IOException invalid) {
            Log.w(TAG, "query=" + request + " event=intent_retry reason=invalid_search_key");
            key = parseSearchKey(requestIntent(service,
                    "Output four pipe-separated fields with no JSON or prose.\n" + prompt));
        }
        if (useOnlyLatest(question, key.getJSONArray("frames"))) {
            Log.i(TAG, "query=" + request + " event=search_key_adjusted"
                    + " reason=single_latest_observation candidate=" + key);
            key.put("frames", new JSONArray().put("latest"));
        }
        Log.i(TAG, "query=" + request + " event=intent_ready elapsed_ms="
                + (SystemClock.elapsedRealtime() - start));
        return key;
    }

    private static String requestIntent(IMINIVAIService service, String prompt)
            throws RemoteException, IOException, InterruptedException {
        int session = service.createSession();
        if (session < 0) throw new IOException("MINI-V text model unavailable");
        CountDownLatch done = new CountDownLatch(1);
        StringBuffer reply = new StringBuffer();
        String[] failure = {null};

        try {
            int accepted = service.inferStream(session, prompt, 48,
                    new ILLMStreamCallback.Stub() {
                        @Override
                        public void onToken(int id, String token) { reply.append(token); }
                        @Override
                        public void onComplete(int id) { done.countDown(); }
                        @Override
                        public void onError(int id, int code, String message) {
                            failure[0] = "Intent inference failed";
                            done.countDown();
                        }
                    });
            if (accepted != 0 || !done.await(20, TimeUnit.SECONDS)) {
                service.cancel(session);
                throw new IOException("Intent inference unavailable or timed out");
            }
            if (failure[0] != null) throw new IOException(failure[0]);
            return reply.toString();
        } finally {
            service.destroySession(session);
        }
    }

    static JSONObject parseSearchKey(String output) throws IOException, JSONException {
        Matcher fields = SEARCH_KEY.matcher(output.trim().toLowerCase(Locale.ROOT));
        if (!fields.matches()) throw new IOException("Call 1 did not return a valid search key");
        String object = fields.group(1);
        String first = fields.group(2);
        String second = fields.group(3);
        long age = Long.parseLong(fields.group(4));
        if (first.equals(second)) throw new IOException("Search key repeats the same frame route");
        if (age > MAX_AGE_SECONDS) throw new IOException("Invalid query time window");
        JSONArray frames = new JSONArray().put(first);
        if (!second.equals("-")) frames.put(second);
        return new JSONObject().put("class", object.equals("-") ? JSONObject.NULL : object)
                .put("frames", frames).put("max_age_s", age);
    }

    static boolean useOnlyLatest(String question, JSONArray frames) {
        return frames.length() == 2
                && ("latest".equals(frames.optString(0)) || "latest".equals(frames.optString(1)))
                && LATEST_DESCRIPTION.matcher(question).find()
                && !ADDITIONAL_VIEW.matcher(question).find();
    }

    private List<Evidence> select(JSONObject intent, HttpJpegSource.Frame current, long now)
            throws IOException, JSONException {
        JSONArray frames = intent.getJSONArray("frames");
        int classId = classId(intent.optString("class"));
        long seconds = intent.getLong("max_age_s");
        long cutoff = seconds > 0 ? now - seconds * 1000 : 0;
        List<Evidence> selected = new ArrayList<>();
        for (int index = 0; index < frames.length(); index++) {
            String route = frames.getString(index);
            Evidence next;
            switch (route) {
                case "current":
                    if (current == null || now - current.receivedWallMs > 3000) {
                        throw new IOException("No recent live frame");
                    }
                    next = new Evidence(current.streamId, current.frameId, current.receivedWallMs, true, current.jpeg);
                    break;
                case "latest":
                case "earliest":
                case "previous":
                    next = retrieve(classId, route, cutoff, now, selected);
                    break;
                default:
                    throw new IOException("Unknown evidence route");
            }
            if (selected.stream().anyMatch(next::sameFrame)) {
                throw new IOException("Two distinct images are required");
            }
            selected.add(next);
        }
        selected.sort(Comparator.comparingLong(frame -> frame.time));
        return selected;
    }

    private Evidence retrieve(int classId, String route, long cutoff, long now, List<Evidence> omit)
            throws IOException {
        record Candidate(File file, String stream, long frame, long time, boolean knownTime) {}
        synchronized (EpisodeArchive.class) {
            File[] folders = episodes.listFiles(File::isDirectory);
            List<Candidate> options = new ArrayList<>();
            if (folders != null) for (File folder : folders) {
                File record = new File(folder, "episode.json");
                if (!record.isFile() || record.length() > 16384) continue;
                try {
                    JSONObject meta = new JSONObject(new String(Files.readAllBytes(record.toPath()),
                            StandardCharsets.UTF_8));
                    if (classId >= 0 && meta.optInt("class_id", -1) != classId) continue;
                    JSONObject image = meta.optJSONObject(route.equals("earliest") ? "entry" : "last_seen");
                    if (image == null || !image.has("jpeg")) image = meta.getJSONObject("best");
                    String name = image.getString("jpeg");
                    if (!name.matches("entry\\.jpg|(best|last)-[0-9]+\\.jpg")) continue;
                    long time = image.optLong("received_wall_ms", 0);
                    boolean knownTime = time > 0;
                    if (!knownTime && cutoff != 0) continue;
                    if (time == 0) time = record.lastModified();
                    long frameId = image.getLong("frame_id");
                    String stream = image.getString("stream_id");
                    if (time < cutoff || time > now || frameId <= 0 || !stream.matches("[a-f0-9]{32}")) continue;
                    if (omit.stream().anyMatch(e -> e.frameId == frameId && e.streamId.equals(stream))) continue;
                    File jpeg = new File(folder, name);
                    if (jpeg.isFile() && jpeg.length() >= 4 && jpeg.length() <= MAX_JPEG) {
                        if (options.stream().noneMatch(e -> e.frame() == frameId && e.stream().equals(stream))) {
                            options.add(new Candidate(jpeg, stream, frameId, time, knownTime));
                        }
                    }
                } catch (IOException | JSONException ignored) {
                    // Ignore incomplete or older records whose JPEG has been pruned.
                }
            }
            Comparator<Candidate> timeOrder = Comparator.comparingLong(Candidate::time)
                    .thenComparing(Candidate::stream).thenComparingLong(Candidate::frame);
            options.sort(route.equals("earliest") ? timeOrder : timeOrder.reversed());
            int index = route.equals("previous") && omit.isEmpty() ? 1 : 0;
            if (options.size() <= index) throw new IOException("No saved frame matches this question");
            Candidate image = options.get(index);
            return new Evidence(image.stream(), image.frame(), image.time(), image.knownTime(),
                    Files.readAllBytes(image.file().toPath()));
        }
    }

    private static int classId(String value) {
        switch (value) {
            case "person": return 0;
            case "bottle": return 39;
            case "cup": return 41;
            case "cell_phone": return 67;
            default: return -1;
        }
    }

    private static void stream(IMINIVAIService service, String request, String question,
            EyesOnImage[] images, Consumer<String> onToken)
            throws RemoteException, InterruptedException, IOException {
        CountDownLatch done = new CountDownLatch(1);
        String[] failure = {null};
        int accepted = service.inferEyesOnVision(request, question, 96, images,
                new IEyesOnVlmCallback.Stub() {
                    @Override
                    public void onToken(String id, String token) {
                        if (request.equals(id)) onToken.accept(token);
                    }
                    @Override
                    public void onComplete(String id) {
                        if (request.equals(id)) done.countDown();
                    }
                    @Override
                    public void onError(String id, String reason) {
                        if (!request.equals(id)) return;
                        failure[0] = reason;
                        done.countDown();
                    }
                });
        if (accepted != 0) throw new IOException("Vendor VLM rejected request (" + accepted + ")");
        boolean finished = false;
        try {
            finished = done.await(90, TimeUnit.SECONDS);
            if (!finished) throw new IOException("Vendor VLM timed out");
            if (failure[0] != null) throw new IOException(failure[0]);
        } finally {
            if (!finished) service.cancelEyesOnVision(request);
        }
    }

    private static String withFrameTimes(String question, List<Evidence> frames) {
        DateTimeFormatter format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z")
                .withZone(ZoneId.systemDefault());
        StringBuilder grounded = new StringBuilder(question);
        grounded.append("\nPhone receipt times for the selected frames:");
        for (int index = 0; index < frames.size(); index++) {
            Evidence evidence = frames.get(index);
            grounded.append("\nImage ").append(index + 1).append(": ")
                    .append(evidence.knownTime ? format.format(Instant.ofEpochMilli(evidence.time)) : "unknown");
        }
        grounded.append("\nUse those timestamps for time questions. Do not infer exact event times.");
        return grounded.toString();
    }

    private static String evidenceLabel(List<Evidence> frames) {
        List<String> ids = new ArrayList<>();
        for (Evidence evidence : frames) ids.add(evidence.streamId.substring(0, 8) + "/" + evidence.frameId);
        return String.join(", ", ids);
    }
}
