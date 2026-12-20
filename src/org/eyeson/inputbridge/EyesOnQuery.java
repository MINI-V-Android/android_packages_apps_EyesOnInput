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
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class EyesOnQuery {
    private static final String TAG = "EyesOnQuery";
    private static final int MAX_JPEG = 1024 * 1024;
    private static final int MAX_VLM_QUESTION = 2048;
    private static final String ROUTE = "current|best|latest|earliest|previous";
    private static final long MAX_AGE_SECONDS = 365L * 24 * 60 * 60;
    private static final Pattern SEARCH_KEY = Pattern.compile(
            "(true|false)\\h*\\|\\h*(person|bottle|cup|cell_phone|-)\\h*\\|\\h*(" + ROUTE
            + "|-)\\h*\\|\\h*(" + ROUTE + "|-)\\h*\\|\\h*([0-9]{1,8})");
    private static final Pattern LATEST_DESCRIPTION = Pattern.compile(
            "\\b(?:what did|describe|what colo[u]r was)\\s+(?:the\\s+)?(?:most recent|last)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ADDITIONAL_VIEW = Pattern.compile(
            "\\b(?:compar\\w*|differ\\w*|chang\\w*|both|between|versus|vs|still|than|first"
            + "|earliest|previous|second|now|currently|before and after)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern OBSERVATION_TIME_QUESTION = Pattern.compile(
            "(?:^|[.!?]\\s+|\\b(?:tell me|do you remember|and)\\s+)when\\s+"
            + "(?:did|was|were|have|had|is|do|you|i|it|that|the)\\b"
            + "|\\b(?:what time|what date|which date|on what day|what day|which day|how long ago)\\b"
            + "|(?:언제|몇\\s*(?:시|분\\s*전|일\\s*전|월\\s*며칠)|며칠\\s*전|"
            + "(?:시각|날짜|시간대)(?:이|가|을|를|은|는)?\\s*(?:뭐|어떻게|알려|말해|비교))",
            Pattern.CASE_INSENSITIVE);
    private static final String INTENT_PROMPT = """
            Decide if answering the final quoted question needs a camera frame.
            If no camera frame is needed, output one word: false
            If a camera frame is needed, output: true|object|first_frame|second_frame|age_seconds
            Questions about the assistant's own name or identity, greetings and general knowledge use false.
            Use true for a concrete scene or object in the live camera view or camera history.
            Use a saved frame for questions asking when the camera saw a scene or object.
            Asking only for the date or time still needs the saved observation.
            Object: person, bottle, cup, cell_phone, or - for another object or the whole scene.
            Frames: current for live, best for past with no order, latest for newest saved,
            earliest for oldest saved, previous for one before latest.
            Past-tense questions such as "did you see" use a saved frame. The second frame is -
            unless asked for two views or a comparison. Age is 0 unless there is an explicit time window.
            Q: "What is the person wearing right now?"
            Key: true|person|current|-|0
            Q: "Did you see a cup?"
            Key: true|cup|best|-|0
            Q: "Compare the first phone you saw with the last phone you saw."
            Key: true|cell_phone|earliest|latest|0
            Q: "What did the bottle from the last five minutes look like?"
            Key: true|bottle|best|-|300
            Q: "When did you see the last phone?"
            Key: true|cell_phone|latest|-|0
            Q: "What name is written on this cup?"
            Key: true|cup|current|-|0
            Q: "What is the capital of France?"
            Key: false
            Q: "너 이름이 뭐야?"
            Key: false
            Q: "What is your name?"
            Key: false
            Q: "What's your name?"
            Key: false
            """;

    private final File episodes;

    EyesOnQuery(File files) {
        episodes = new File(files, "episodes");
    }

    record ReplyContext(String question, String answer) {}

    record Trace(String requestId, String searchKey, List<Evidence> frames) {}

    static final class Evidence {
        final String streamId;
        final long frameId;
        final long time;
        final boolean knownTime;
        final byte[] jpeg;
        final String episode;
        final String episodeMetadata;
        final double confidence;

        Evidence(String streamId, long frameId, long time, boolean knownTime, byte[] jpeg,
                String episode, String episodeMetadata, double confidence) {
            this.streamId = streamId;
            this.frameId = frameId;
            this.time = time;
            this.knownTime = knownTime;
            this.jpeg = jpeg;
            this.episode = episode;
            this.episodeMetadata = episodeMetadata;
            this.confidence = confidence;
        }

        boolean sameFrame(Evidence other) {
            return frameId == other.frameId && streamId.equals(other.streamId);
        }
    }

    Trace answer(String question, HttpJpegSource.Frame current, ReplyContext replyTo,
            Consumer<String> onStatus, Consumer<String> onToken)
            throws IOException, InterruptedException, RemoteException, JSONException {
        IBinder binder = ServiceManager.checkService("miniv_ai");
        if (binder == null) throw new IOException("MINI-V service unavailable");
        IMINIVAIService service = IMINIVAIService.Stub.asInterface(binder);
        String request = UUID.randomUUID().toString().replace("-", "");
        try {
            return answer(service, request, question, current, replyTo, onStatus, onToken);
        } catch (IOException | InterruptedException | RemoteException | JSONException | IllegalArgumentException
                | SecurityException error) {
            Log.w(TAG, "query=" + request + " status=" + error.getClass().getSimpleName());
            throw error;
        }
    }

    private Trace answer(IMINIVAIService service, String request, String question,
            HttpJpegSource.Frame current, ReplyContext replyTo,
            Consumer<String> onStatus, Consumer<String> onToken)
            throws IOException, InterruptedException, RemoteException, JSONException {
        long started = SystemClock.elapsedRealtime();
        long now = System.currentTimeMillis();
        onStatus.accept(replyTo != null ? "Selecting current frame…" : "Finding evidence…");
        JSONObject intent = replyTo != null ? parseSearchKey("true|-|current|-|0")
                : resolveIntent(service, question, request);
        Log.i(TAG, "query=" + request + " event=search_key key=" + intent);
        if (!intent.getBoolean("needs_frame")) {
            onStatus.accept("Generating answer…");
            requestText(service, question, 128, "Text inference", onToken);
            Log.i(TAG, "query=" + request + " status=ok route=text_only elapsed_ms="
                    + (SystemClock.elapsedRealtime() - started));
            return new Trace(request, intent.toString(), List.of());
        }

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
                        + " frame=" + frame.frameId + " bytes=" + frame.jpeg.length
                        + (frame.episode == null ? " source=live" : " source=archive episode="
                                + frame.episode + " confidence=" + frame.confidence)
                        + (frame.knownTime ? " received_wall_ms=" + frame.time : ""));
            }
            onStatus.accept("Reading " + selected.size() + " frame(s)…");
            TimeContext time = withFrameTimes(question, selected, now);
            EyesOnTemporalReply reply = selected.size() == 2
                    ? new EyesOnTemporalReply(question, time.labels(), time.korean(), time.requested(), onToken) : null;
            stream(service, request, withReplyContext(time.prompt(), replyTo), images,
                    reply == null ? onToken : reply);
            if (reply != null) reply.finish();
            Log.i(TAG, "query=" + request + " status=ok elapsed_ms="
                    + (SystemClock.elapsedRealtime() - started));
            return new Trace(request, intent.toString(), List.copyOf(selected));
        } finally {
            for (EyesOnImage image : images) if (image != null) image.jpeg.close();
        }
    }

    private static JSONObject resolveIntent(IMINIVAIService service, String question, String request)
            throws RemoteException, IOException, InterruptedException, JSONException {
        long start = SystemClock.elapsedRealtime();
        String subject = EyesOnQueryTime.todayComparisonClass(question);
        if (subject != null) {
            JSONObject key = parseSearchKey("true|" + subject + "|earliest|latest|0");
            applyQuestionConstraints(question, key);
            Log.i(TAG, "query=" + request + " event=intent_ready source=question_constraints elapsed_ms="
                    + (SystemClock.elapsedRealtime() - start));
            return key;
        }
        String prompt = INTENT_PROMPT + "Q: " + JSONObject.quote(question) + "\nKey:";
        String output = requestIntent(service, prompt);
        JSONObject key;
        try {
            key = parseSearchKey(output);
        } catch (IOException invalid) {
            Log.w(TAG, "query=" + request + " event=intent_retry reason=invalid_search_key");
            key = parseSearchKey(requestIntent(service,
                    "Output false for text-only questions or five pipe-separated fields for "
                    + "camera questions. Use no JSON or prose.\n" + prompt));
        }
        String candidate = key.toString();
        applyQuestionConstraints(question, key);
        if (!candidate.equals(key.toString())) {
            Log.i(TAG, "query=" + request + " event=search_key_adjusted"
                    + " reason=question_constraints candidate=" + candidate);
        }
        Log.i(TAG, "query=" + request + " event=intent_ready elapsed_ms="
                + (SystemClock.elapsedRealtime() - start));
        return key;
    }

    private static String requestIntent(IMINIVAIService service, String prompt)
            throws RemoteException, IOException, InterruptedException {
        StringBuffer reply = new StringBuffer();
        requestText(service, prompt, 48, "Search key inference", reply::append);
        return reply.toString();
    }

    private static void requestText(IMINIVAIService service, String prompt, int maxTokens,
            String operation, Consumer<String> onToken)
            throws RemoteException, IOException, InterruptedException {
        int session = service.createSession();
        if (session < 0) throw new IOException("MINI-V text model unavailable");
        CountDownLatch done = new CountDownLatch(1);
        String failureMessage = operation + " failed";
        String[] failure = {null};

        try {
            int accepted = service.inferStream(session, prompt, maxTokens,
                    new ILLMStreamCallback.Stub() {
                        @Override
                        public void onToken(int id, String token) { onToken.accept(token); }
                        @Override
                        public void onComplete(int id) { done.countDown(); }
                        @Override
                        public void onError(int id, int code, String message) {
                            failure[0] = failureMessage;
                            done.countDown();
                        }
                    });
            if (accepted != 0 || !done.await(20, TimeUnit.SECONDS)) {
                service.cancel(session);
                throw new IOException(failureMessage + " (unavailable or timed out)");
            }
            if (failure[0] != null) throw new IOException(failure[0]);
        } finally {
            service.destroySession(session);
        }
    }

    static JSONObject parseSearchKey(String output) throws IOException, JSONException {
        String normalized = output.strip().toLowerCase(Locale.ROOT);
        if (normalized.equals("false") || normalized.equals("false.")) normalized = "false|-|-|-|0";
        Matcher fields = SEARCH_KEY.matcher(normalized);
        if (!fields.matches()) throw new IOException("Call 1 did not return a valid search key");
        boolean needsFrame = Boolean.parseBoolean(fields.group(1));
        String object = fields.group(2);
        String first = fields.group(3);
        String second = fields.group(4);
        long age = Long.parseLong(fields.group(5));
        JSONArray frames = new JSONArray();
        if (needsFrame) {
            if (first.equals("-") || first.equals(second)) {
                throw new IOException("Search key needs distinct frame routes");
            }
            if (age > MAX_AGE_SECONDS) throw new IOException("Invalid query time window");
            frames.put(first);
            if (!second.equals("-")) frames.put(second);
        } else if (!object.equals("-") || !first.equals("-") || !second.equals("-") || age != 0) {
            throw new IOException("Text-only search key contains a frame constraint");
        }
        return new JSONObject().put("class", object.equals("-") ? JSONObject.NULL : object)
                .put("frames", frames).put("max_age_s", age).put("needs_frame", needsFrame);
    }

    static void applyQuestionConstraints(String question, JSONObject key) throws JSONException, IOException {
        long age = EyesOnQueryTime.ageSeconds(question);
        String route = EyesOnQueryTime.savedRoute(question, age);
        // A direct question about a known camera observation needs its stored timestamp.
        String observedClass = route == null ? null : EyesOnQueryTime.savedObservationTimeClass(question);
        if (observedClass != null) key.put("class", observedClass).put("needs_frame", true);
        if (!key.getBoolean("needs_frame")) return;
        if (age > MAX_AGE_SECONDS) throw new IOException("Invalid query time window");
        key.put("max_age_s", age);
        if (EyesOnQueryTime.todayOnly(question)) key.put("day", "today");
        if (EyesOnQueryTime.todayEndpoints(question)) {
            key.put("frames", new JSONArray().put("earliest").put("latest"));
            return;
        }
        if (route == null && useOnlyLatest(question, key.getJSONArray("frames"))) route = "latest";
        if (route != null) key.put("frames", new JSONArray().put(route));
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
        boolean today = "today".equals(intent.optString("day"));
        if (today) {
            ZoneId zone = ZoneId.systemDefault();
            LocalDate date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
            cutoff = Math.max(cutoff, date.atStartOfDay(zone).toInstant().toEpochMilli());
        }
        List<Evidence> selected = new ArrayList<>();
        for (int index = 0; index < frames.length(); index++) {
            String route = frames.getString(index);
            Evidence next;
            switch (route) {
                case "current":
                    if (current == null || now - current.receivedWallMs > 3000
                            || (today && current.receivedWallMs < cutoff)) {
                        throw new IOException("No recent live frame");
                    }
                    next = new Evidence(current.streamId, current.frameId, current.receivedWallMs, true,
                            current.jpeg, null, null, -1);
                    break;
                case "best":
                case "latest":
                case "earliest":
                case "previous":
                    next = retrieve(classId, route, cutoff, now, selected, today);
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

    private record Candidate(File file, String stream, long frame, long time, boolean knownTime,
            double confidence) {}

    private Evidence retrieve(int classId, String route, long cutoff, long now, List<Evidence> omit,
            boolean today) throws IOException {
        boolean byConfidence = route.equals("best") && classId >= 0;
        // A day's first saved frame may be inside an episode that started the previous day.
        boolean allRepresentatives = byConfidence || (today
                && (route.equals("earliest") || route.equals("latest")));
        Comparator<Candidate> timeOrder = Comparator.comparingLong(Candidate::time)
                .thenComparing(Candidate::stream).thenComparingLong(Candidate::frame);
        Comparator<Candidate> order = byConfidence
                ? Comparator.comparingDouble(Candidate::confidence).thenComparing(timeOrder).reversed()
                : route.equals("earliest") ? timeOrder : timeOrder.reversed();
        synchronized (EpisodeArchive.class) {
            File[] folders = episodes.listFiles(File::isDirectory);
            Map<String, Candidate> options = new LinkedHashMap<>();
            if (folders != null) for (File folder : folders) {
                File record = new File(folder, "episode.json");
                if (!record.isFile() || record.length() > 16384) continue;
                try {
                    JSONObject meta = new JSONObject(new String(Files.readAllBytes(record.toPath()),
                            StandardCharsets.UTF_8));
                    if (classId >= 0 && meta.optInt("class_id", -1) != classId) continue;
                    if (allRepresentatives) {
                        for (String role : List.of("best", "last_seen", "entry")) {
                            addCandidate(options, record, meta.optJSONObject(role), cutoff, now, omit, order);
                        }
                    } else {
                        JSONObject image = meta.optJSONObject(route.equals("earliest") ? "entry" : "last_seen");
                        if (image == null || !image.has("jpeg")) image = meta.optJSONObject("best");
                        addCandidate(options, record, image, cutoff, now, omit, order);
                    }
                } catch (IOException | JSONException ignored) {
                    // Ignore incomplete or older records whose JPEG has been pruned.
                }
            }
            List<Candidate> ranked = new ArrayList<>(options.values());
            ranked.sort(order);
            int index = route.equals("previous") && omit.isEmpty() ? 1 : 0;
            while (index < ranked.size()) {
                Candidate image = ranked.get(index++);
                byte[] jpeg;
                try {
                    jpeg = Files.readAllBytes(image.file().toPath());
                } catch (IOException unreadable) {
                    continue;
                }
                if (jpeg.length < 4 || jpeg.length > MAX_JPEG || jpeg[0] != (byte) 0xff
                        || jpeg[1] != (byte) 0xd8 || jpeg[jpeg.length - 2] != (byte) 0xff
                        || jpeg[jpeg.length - 1] != (byte) 0xd9) continue;
                return new Evidence(image.stream(), image.frame(), image.time(), image.knownTime(), jpeg,
                        image.file().getParentFile().getName(), episodeMetadata(image.file().getParentFile()),
                        image.confidence());
            }
            throw new IOException("No saved frame matches this question");
        }
    }

    private static void addCandidate(Map<String, Candidate> options, File record, JSONObject image,
            long cutoff, long now, List<Evidence> omit, Comparator<Candidate> order) {
        if (image == null) return;
        String name = image.optString("jpeg");
        if (!name.matches("entry\\.jpg|(best|last)-[0-9]+\\.jpg")) return;
        long time = image.optLong("received_wall_ms", 0);
        boolean knownTime = time > 0;
        if (!knownTime && cutoff != 0) return;
        if (time == 0) time = record.lastModified();
        long frameId = image.optLong("frame_id", 0);
        String stream = image.optString("stream_id");
        if (time < cutoff || time > now || frameId <= 0 || !stream.matches("[a-f0-9]{32}")) return;
        if (omit.stream().anyMatch(e -> e.frameId == frameId && e.streamId.equals(stream))) return;
        File jpeg = new File(record.getParentFile(), name);
        if (!jpeg.isFile() || jpeg.length() < 4 || jpeg.length() > MAX_JPEG) return;
        double confidence = image.optDouble("confidence", -1);
        if (!Double.isFinite(confidence) || confidence < 0 || confidence > 1) confidence = -1;
        Candidate candidate = new Candidate(jpeg, stream, frameId, time, knownTime, confidence);
        options.merge(stream + "/" + frameId, candidate,
                (a, b) -> order.compare(a, b) <= 0 ? a : b);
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

    private record TimeContext(String prompt, List<String> labels, boolean korean, boolean requested) {}

    private static TimeContext withFrameTimes(String question, List<Evidence> frames, long queryTime) {
        boolean korean = question.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp)
                == Character.UnicodeScript.HANGUL);
        boolean requested = OBSERVATION_TIME_QUESTION.matcher(question.strip()).find();
        if (!requested) {
            List<String> labels = new ArrayList<>(frames.size());
            for (int index = 0; index < frames.size(); index++) {
                boolean live = frames.get(index).episode == null;
                labels.add(korean ? (live ? "지금" : index == 0 ? "전에" : "나중에")
                        : (live ? "now" : index == 0 ? "earlier" : "later"));
            }
            return new TimeContext(question + "\nDescribe the evidence in the question's language. "
                    + "Leave out observation dates and clock times. For a comparison, refer to the "
                    + "earlier, later or current scene as needed, using the order of the attached scenes.",
                    labels, korean, false);
        }

        ZoneId zone = ZoneId.systemDefault();
        LocalDate queryDate = Instant.ofEpochMilli(queryTime).atZone(zone).toLocalDate();
        List<String> observationTimes = new ArrayList<>(frames.size());
        for (Evidence frame : frames) {
            observationTimes.add(frame.knownTime ? observationTime(frame.time, zone, queryDate, korean) : null);
        }
        boolean sameSavedMinute = frames.size() == 2 && frames.get(0).episode != null
                && frames.get(1).episode != null && observationTimes.get(0) != null
                && observationTimes.get(0).equals(observationTimes.get(1));
        List<String> labels = new ArrayList<>(frames.size());
        StringBuilder grounded = new StringBuilder(question)
                .append("\nTime labels for the attached scenes (phone local time, minute precision):");
        for (int index = 0; index < frames.size(); index++) {
            Evidence frame = frames.get(index);
            String time = observationTimes.get(index);
            boolean live = frame.episode == null;
            String label;
            if (live && time == null) {
                label = korean ? "지금" : "now";
            } else if (time == null) {
                label = korean ? "전에 저장한 장면(시각 미상)" : "in the saved scene (time unknown)";
            } else if (sameSavedMinute) {
                label = korean ? time + (index == 0 ? " 먼저" : " 나중에")
                        : (index == 0 ? "earlier " : "later ") + time;
            } else {
                label = time;
            }
            labels.add(label);
            grounded.append("\nImage ").append(index + 1).append(" time label: ").append(JSONObject.quote(label));
        }
        grounded.append(korean ? "\nAnswer in Korean. " : "\nAnswer in the question's language. ")
                .append("Use the observation times that answer the question. "
                + "Keep times approximate and refer to scenes in natural speech. "
                + "If the target is not visible at a time, say so for that time.");
        return new TimeContext(grounded.toString(), labels, korean, true);
    }

    private static String observationTime(long millis, ZoneId zone, LocalDate queryDate, boolean korean) {
        ZonedDateTime minute = Instant.ofEpochMilli(millis).atZone(zone).truncatedTo(ChronoUnit.MINUTES);
        LocalDate date = minute.toLocalDate();
        Locale locale = korean ? Locale.KOREAN : Locale.ENGLISH;
        String day = "";
        if (date.equals(queryDate.minusDays(1))) {
            day = korean ? "어제 " : "yesterday ";
        } else if (date.equals(queryDate.minusDays(2))) {
            day = korean ? "그제 " : "the day before yesterday ";
        } else if (!date.equals(queryDate)) {
            String pattern = date.getYear() == queryDate.getYear() ? (korean ? "M월 d일 " : "MMM d ")
                    : (korean ? "yyyy년 M월 d일 " : "MMM d, yyyy ");
            day = (korean ? "" : "on ") + date.format(DateTimeFormatter.ofPattern(pattern, locale));
        }
        String pattern = korean ? (minute.getMinute() == 0 ? "a h시" : "a h시 m분") : "h:mm a";
        String clock = minute.format(DateTimeFormatter.ofPattern(pattern, locale));
        return korean ? day + clock + "쯤" : day + "around " + clock;
    }

    private static String episodeMetadata(File folder) {
        File record = new File(folder, "episode.json");
        if (record.length() > 16384) return null;
        try {
            return new String(Files.readAllBytes(record.toPath()), StandardCharsets.UTF_8);
        } catch (IOException unavailable) {
            return null;
        }
    }

    private static String withReplyContext(String prompt, ReplyContext reply) {
        if (reply == null) return prompt;
        String instruction = "A reply to an earlier answer. Use the live frame for visual evidence.\nEarlier question: ";
        String answerLabel = "\nEarlier answer: ";
        String newLabel = "\nFollow-up question and frame:\n";
        int available = MAX_VLM_QUESTION - prompt.length() - instruction.length()
                - answerLabel.length() - newLabel.length();
        if (available <= 0) return prompt;
        String question = contextExcerpt(reply.question(), Math.min(280, available / 3));
        String answer = contextExcerpt(reply.answer(), Math.min(420, available - question.length()));
        return instruction + question + answerLabel + answer + newLabel + prompt;
    }

    private static String contextExcerpt(String value, int limit) {
        String sanitized = value.replace('<', ' ').replace('\n', ' ').replace('\r', ' ');
        int end = Math.min(sanitized.length(), limit);
        if (end > 0 && Character.isHighSurrogate(sanitized.charAt(end - 1))) end--;
        return sanitized.substring(0, end).trim();
    }
}
