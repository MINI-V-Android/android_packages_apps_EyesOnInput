package org.eyeson.inputbridge;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Locale;

import static org.eyeson.inputbridge.EyesOnChatView.button;
import static org.eyeson.inputbridge.EyesOnChatView.dp;
import static org.eyeson.inputbridge.EyesOnChatView.line;
import static org.eyeson.inputbridge.EyesOnChatView.outlined;
import static org.eyeson.inputbridge.EyesOnChatView.text;

final class EyesOnEvidenceDialog {
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(Locale.getDefault());

    private EyesOnEvidenceDialog() {}

    static AlertDialog show(Context context, EyesOnChatView.Palette palette, EyesOnQuery.Trace trace) {
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(outlined(context, palette.surface, 18));
        panel.setClipToOutline(true);

        LinearLayout titleBar = new LinearLayout(context);
        titleBar.setGravity(Gravity.CENTER_VERTICAL);
        titleBar.setPadding(dp(context, 16), dp(context, 3), dp(context, 8), dp(context, 3));
        TextView title = text(context, "Evidence", 19, palette.fg);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        titleBar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button close = button(context, "×", palette.surface, palette.fg);
        close.setTextSize(22);
        close.setContentDescription("Close evidence");
        titleBar.addView(close, new LinearLayout.LayoutParams(dp(context, 48), dp(context, 48)));
        panel.addView(titleBar, new LinearLayout.LayoutParams(-1, -2));
        panel.addView(line(context, palette.outline), new LinearLayout.LayoutParams(-1, dp(context, 1)));

        int maxBodyHeight = (int) (context.getResources().getDisplayMetrics().heightPixels * .67);
        ScrollView scroll = new ScrollView(context) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int available = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED
                        ? maxBodyHeight : Math.min(maxBodyHeight, MeasureSpec.getSize(heightSpec));
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST));
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 12));
        for (EyesOnQuery.Evidence frame : trace.frames()) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            if (body.getChildCount() > 0) params.topMargin = dp(context, 12);
            body.addView(frameCard(context, palette, frame), params);
        }
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        AlertDialog dialog = new AlertDialog.Builder(context, android.R.style.Theme_Material_Light_Dialog_Alert)
                .create();
        dialog.setView(panel, 0, 0, 0, 0);
        close.setOnClickListener(view -> dialog.dismiss());
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = Math.min(context.getResources().getDisplayMetrics().widthPixels - dp(context, 32),
                    dp(context, 440));
            window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        return dialog;
    }

    private static LinearLayout frameCard(Context context, EyesOnChatView.Palette palette, EyesOnQuery.Evidence frame) {
        EyesOnEvidenceLabel label = EyesOnEvidenceLabel.from(frame);
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(outlined(context, palette.surface, 12));
        card.setClipToOutline(true);
        // Keep the image inside the border, including where its edges touch the table.
        card.setPadding(dp(context, 1), dp(context, 1), dp(context, 1), dp(context, 1));

        LinearLayout heading = new LinearLayout(context);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(dp(context, 11), dp(context, 8), dp(context, 11), dp(context, 8));
        TextView frameNumber = text(context, "Frame #" + frame.frameId, 14, palette.fg);
        frameNumber.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.addView(frameNumber, new LinearLayout.LayoutParams(0, -2, 1));
        heading.addView(text(context, frame.episode == null ? "Live frame" : "Saved frame", 12, palette.dim));
        card.addView(heading, new LinearLayout.LayoutParams(-1, -2));

        ImageView image = new ImageView(context);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setBackgroundColor(palette.accent);
        image.setContentDescription("VLM input frame " + frame.frameId);
        image.setImageBitmap(BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.length));
        card.addView(image, new LinearLayout.LayoutParams(-1, dp(context, 200)));

        if (!label.className().isEmpty()) row(card, palette, "Class", label.className());
        row(card, palette, "Episode position", label.positions());
        if (frame.knownTime) {
            row(card, palette, "Received", TIME.format(Instant.ofEpochMilli(frame.time).atZone(ZoneId.systemDefault())));
        }
        if (frame.confidence >= 0) {
            row(card, palette, "Detector score", Math.round(frame.confidence * 100) + "%");
        }
        if (!label.state().isEmpty()) row(card, palette, "Episode state", label.state());
        return card;
    }

    private static void row(LinearLayout table, EyesOnChatView.Palette palette, String key, String value) {
        Context context = table.getContext();
        table.addView(line(context, palette.rule), new LinearLayout.LayoutParams(-1, dp(context, 1)));
        LinearLayout row = new LinearLayout(context);
        row.setPadding(dp(context, 11), dp(context, 7), dp(context, 11), dp(context, 7));
        TextView label = text(context, key, 12, palette.dim);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 5));
        TextView detail = text(context, value, 13, palette.fg);
        detail.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        row.addView(detail, new LinearLayout.LayoutParams(0, -2, 7));
        table.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }
}
