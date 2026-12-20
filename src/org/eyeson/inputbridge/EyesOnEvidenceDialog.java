package org.eyeson.inputbridge;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.eyeson.inputbridge.EyesOnChatView.dp;
import static org.eyeson.inputbridge.EyesOnChatView.shape;
import static org.eyeson.inputbridge.EyesOnChatView.text;

final class EyesOnEvidenceDialog {
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(Locale.getDefault());

    private EyesOnEvidenceDialog() {}

    static AlertDialog show(Context context, EyesOnChatView.Palette palette, EyesOnQuery.Trace trace) {
        ScrollView scroll = new ScrollView(context);
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(context, 18), dp(context, 12), dp(context, 18), dp(context, 10));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));

        if (trace.frames().isEmpty()) {
            add(body, text(context, "No frames used", 14, palette.dim), 0);
        }
        Map<String, List<EyesOnQuery.Evidence>> episodes = new LinkedHashMap<>();
        for (EyesOnQuery.Evidence frame : trace.frames()) {
            String caption = (frame.episode == null ? "Live frame" : "Saved frame")
                    + (frame.knownTime ? " · " + time(frame.time) : "");
            TextView label = text(context, caption + "\n" + frame.streamId.substring(0, 8) + "/" + frame.frameId,
                    13, palette.dim);
            add(body, label, 8);
            ImageView jpeg = new ImageView(context);
            jpeg.setContentDescription(caption + ", frame " + frame.frameId);
            jpeg.setScaleType(ImageView.ScaleType.FIT_CENTER);
            jpeg.setBackground(shape(context, palette.field, 12));
            jpeg.setImageBitmap(BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.length));
            body.addView(jpeg, new LinearLayout.LayoutParams(-1, dp(context, 176)));
            if (frame.episode != null) episodes.computeIfAbsent(frame.episode, ignored -> new ArrayList<>()).add(frame);
        }

        if (!episodes.isEmpty()) {
            heading(body, palette, episodes.size() == 1 ? "Episode" : "Episodes");
            for (List<EyesOnQuery.Evidence> used : episodes.values()) showEpisode(body, palette, used);
        }
        heading(body, palette, "Search key");
        String key = trace.searchKey();
        try {
            key = new JSONObject(key).toString(2);
        } catch (JSONException ignored) {
            // Keep the stored key readable even if it was written by an older version.
        }
        TextView tokens = text(context, key, 14, palette.fg);
        tokens.setTypeface(Typeface.MONOSPACE);
        tokens.setTextIsSelectable(true);
        add(body, tokens, 5);
        return new AlertDialog.Builder(context, palette.dark ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle("Answer details").setView(scroll).setPositiveButton("Close", null).show();
    }

    private static void showEpisode(LinearLayout body, EyesOnChatView.Palette palette,
            List<EyesOnQuery.Evidence> used) {
        EyesOnQuery.Evidence first = used.get(0);
        JSONObject record = new JSONObject();
        if (first.episodeMetadata != null) try {
            record = new JSONObject(first.episodeMetadata);
        } catch (JSONException ignored) {
            // An older record can still be identified by its episode and frame IDs.
        }
        String className = switch (record.optInt("class_id", -1)) {
            case 0 -> "Person";
            case 39 -> "Bottle";
            case 41 -> "Cup";
            case 67 -> "Phone";
            default -> "Saved episode";
        };
        StringBuilder details = new StringBuilder(className);
        String state = record.optString("state");
        if (!state.isBlank()) details.append(" · ").append(state);
        long firstSeen = observed(record.optJSONObject("entry"));
        long lastSeen = observed(record.optJSONObject("last_seen"));
        if (firstSeen > 0) details.append("\nFirst seen · ").append(time(firstSeen));
        if (lastSeen > 0) details.append("\nLast seen · ").append(time(lastSeen));
        details.append("\nUsed frames · ");
        for (int index = 0; index < used.size(); index++) {
            EyesOnQuery.Evidence frame = used.get(index);
            if (index > 0) details.append(", ");
            details.append(frame.frameId);
            if (frame.confidence >= 0) details.append(" (").append(Math.round(frame.confidence * 100)).append("%)");
        }
        details.append("\nEpisode ID · ").append(first.episode);
        TextView card = text(body.getContext(), details, 14, palette.fg);
        card.setTextIsSelectable(true);
        card.setBackground(shape(body.getContext(), palette.field, 11));
        int padding = dp(body.getContext(), 9);
        card.setPadding(padding, padding, padding, padding);
        add(body, card, 6);
    }

    private static void heading(LinearLayout body, EyesOnChatView.Palette palette, String label) {
        TextView heading = text(body.getContext(), label, 15, palette.fg);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        add(body, heading, 14);
    }

    private static void add(LinearLayout body, TextView line, int topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(body.getContext(), topDp);
        body.addView(line, params);
    }

    private static long observed(JSONObject frame) {
        return frame == null ? 0 : frame.optLong("received_wall_ms", 0);
    }

    private static String time(long millis) {
        return TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }
}
