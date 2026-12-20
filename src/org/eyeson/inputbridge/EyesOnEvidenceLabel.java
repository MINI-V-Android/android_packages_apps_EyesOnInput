package org.eyeson.inputbridge;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Human-readable labels for the exact frame used in an answer. */
record EyesOnEvidenceLabel(long frameId, String className, String position, String positions, String state) {
    static EyesOnEvidenceLabel from(EyesOnQuery.Evidence frame) {
        return from(frame.streamId, frame.frameId, frame.episode, frame.episodeMetadata);
    }

    static EyesOnEvidenceLabel from(String stream, long id, String episode, String metadata) {
        if (episode == null) return new EyesOnEvidenceLabel(id, "", "Current", "Current", "");
        JSONObject record = new JSONObject();
        if (metadata != null) {
            try {
                record = new JSONObject(metadata);
            } catch (JSONException ignored) {
                // The frame can still be opened when an older episode lacks readable metadata.
            }
        }
        String subject = switch (record.optInt("class_id", -1)) {
            case 0 -> "Person";
            case 39 -> "Bottle";
            case 41 -> "Cup";
            case 67 -> "Phone";
            default -> "";
        };
        List<String> roles = new ArrayList<>(3);
        if (isFrame(record.optJSONObject("entry"), stream, id)) roles.add("Entry");
        if (isFrame(record.optJSONObject("last_seen"), stream, id)) roles.add("Last seen");
        if (isFrame(record.optJSONObject("best"), stream, id)) roles.add("Best");
        if (roles.isEmpty()) roles.add("Saved");
        return new EyesOnEvidenceLabel(id, subject, roles.get(0), String.join(" / ", roles),
                record.optString("state", ""));
    }

    private static boolean isFrame(JSONObject candidate, String stream, long id) {
        return candidate != null && candidate.optLong("frame_id", -1) == id
                && stream.equals(candidate.optString("stream_id", stream));
    }

    String summary(boolean compact) {
        String subject = className.isEmpty() ? (position.equals("Current") ? "Live" : "Saved") : className;
        return "#" + frameId + (compact ? " " + subject + "/" + position
                : " | " + subject + " | " + position);
    }
}
