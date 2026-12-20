package org.eyeson.inputbridge;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class EyesOnChatView extends LinearLayout {
    private static final int REPLY_ACTION = 0x00e95001;

    static final class Palette {
        final boolean dark;
        final int background, surface, outline, fg, dim, accent, accentText, sent, field, error;

        Palette(Context context) {
            dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            background = dark ? 0xff101514 : 0xfff6f8f7;
            surface = dark ? 0xff202926 : 0xffffffff;
            outline = dark ? 0xff354541 : 0xffdce5e0;
            fg = dark ? 0xffeef4f0 : 0xff18231e;
            dim = dark ? 0xffadbfb6 : 0xff506459;
            accent = dark ? 0xff8be1bb : 0xff006b4a;
            accentText = dark ? 0xff062e20 : Color.WHITE;
            sent = dark ? 0xff193f31 : 0xffd5f1e3;
            field = dark ? 0xff1b2421 : 0xffebf1ed;
            error = dark ? 0xffffb7aa : 0xffa52d20;
        }
    }

    static final class Entry {
        final String question;
        final Entry replyTo;
        long id;
        String answer = "";
        String error;
        String status = "Finding evidence…";
        String searchKey;
        boolean pending = true;
        EyesOnQuery.Trace unsavedTrace;

        Entry(String question, Entry replyTo) {
            this.question = question;
            this.replyTo = replyTo;
        }

        boolean hasDetails() { return !pending && searchKey != null; }

        boolean canReply() { return !pending && error == null && !answer.isBlank(); }
    }

    private final Palette colors;
    private final BiConsumer<String, Entry> onSend;
    private final Consumer<Entry> onDetails;
    private final List<Entry> entries = new ArrayList<>();
    private final Transcript adapter = new Transcript();
    private final ListView transcript;
    private final EditText question;
    private final Button send;
    private final LinearLayout quoteBar;
    private final TextView quote;
    private final TextView notice;
    private Entry replyTo;
    private boolean ready;
    private boolean busy;

    EyesOnChatView(Context context, Palette colors, BiConsumer<String, Entry> onSend, Consumer<Entry> onDetails) {
        super(context);
        this.colors = colors;
        this.onSend = onSend;
        this.onDetails = onDetails;
        setOrientation(VERTICAL);

        FrameLayout transcriptPanel = new FrameLayout(context);
        transcript = new ListView(context);
        transcript.setDivider(null);
        transcript.setSelector(new ColorDrawable(Color.TRANSPARENT));
        transcript.setStackFromBottom(true);
        transcript.setTranscriptMode(ListView.TRANSCRIPT_MODE_NORMAL);
        transcript.setPadding(dp(context, 13), dp(context, 8), dp(context, 13), dp(context, 8));
        transcript.setClipToPadding(false);
        transcriptPanel.addView(transcript, new FrameLayout.LayoutParams(-1, -1));
        TextView empty = text(context, "Ask about a scene", 16, colors.dim);
        empty.setGravity(Gravity.CENTER);
        transcriptPanel.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        transcript.setEmptyView(empty);
        transcript.setAdapter(adapter);
        addView(transcriptPanel, new LayoutParams(-1, 0, 1));

        LinearLayout composer = new LinearLayout(context);
        composer.setOrientation(VERTICAL);
        composer.setPadding(dp(context, 12), dp(context, 5), dp(context, 12), dp(context, 8));
        composer.setBackgroundColor(colors.background);
        quoteBar = new LinearLayout(context);
        quoteBar.setGravity(Gravity.CENTER_VERTICAL);
        quoteBar.setBackground(shape(context, colors.sent, 12));
        quoteBar.setPadding(dp(context, 11), dp(context, 4), dp(context, 4), dp(context, 4));
        quote = text(context, "", 13, colors.fg);
        quote.setMaxLines(2);
        quote.setEllipsize(TextUtils.TruncateAt.END);
        quoteBar.addView(quote, new LayoutParams(0, -2, 1));
        Button clear = button(context, "×", colors.surface, colors.fg);
        clear.setContentDescription("Cancel reply");
        clear.setOnClickListener(view -> setReply(null));
        quoteBar.addView(clear, new LayoutParams(dp(context, 48), dp(context, 48)));
        quoteBar.setVisibility(GONE);
        LayoutParams quoteParams = new LayoutParams(-1, -2);
        quoteParams.bottomMargin = dp(context, 6);
        composer.addView(quoteBar, quoteParams);

        notice = text(context, "", 13, colors.error);
        notice.setVisibility(GONE);
        composer.addView(notice, new LayoutParams(-1, -2));

        LinearLayout input = new LinearLayout(context);
        input.setGravity(Gravity.BOTTOM);
        question = new EditText(context);
        question.setSingleLine(true);
        question.setHint("Message EyesOn");
        question.setTextColor(colors.fg);
        question.setHintTextColor(colors.dim);
        question.setTextSize(16);
        question.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        question.setImeOptions(EditorInfo.IME_ACTION_SEND);
        question.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1600)});
        question.setPadding(dp(context, 14), dp(context, 11), dp(context, 14), dp(context, 11));
        question.setBackground(shape(context, colors.field, 20));
        question.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            submit();
            return true;
        });
        input.addView(question, new LayoutParams(0, dp(context, 49), 1));
        send = button(context, "Send", colors.accent, colors.accentText);
        send.setEnabled(false);
        send.setOnClickListener(view -> submit());
        LayoutParams sendParams = new LayoutParams(dp(context, 74), dp(context, 48));
        sendParams.leftMargin = dp(context, 8);
        input.addView(send, sendParams);
        composer.addView(input, new LayoutParams(-1, -2));
        addView(composer, new LayoutParams(-1, -2));
    }

    void load(List<EyesOnChatStore.Turn> history) {
        Map<Long, Entry> loaded = new HashMap<>();
        for (EyesOnChatStore.Turn turn : history) {
            Entry entry = new Entry(turn.question(), loaded.get(turn.replyTo()));
            entry.id = turn.id();
            entry.answer = turn.answer();
            entry.error = turn.error();
            entry.searchKey = turn.searchKey();
            entry.pending = false;
            loaded.put(entry.id, entry);
            entries.add(entry);
        }
        adapter.notifyDataSetChanged();
        if (!entries.isEmpty()) transcript.setSelection(entries.size() - 1);
        ready = true;
        send.setEnabled(!busy);
    }

    Entry begin(String text, Entry reply) {
        Entry entry = new Entry(text, reply);
        entries.add(entry);
        question.setText("");
        showNotice(null);
        setReply(null);
        busy = true;
        send.setEnabled(false);
        adapter.notifyDataSetChanged();
        transcript.setSelection(entries.size() - 1);
        return entry;
    }

    void status(Entry entry, String status) {
        entry.status = status;
        refresh(entry);
    }

    void append(Entry entry, String token) {
        entry.answer += token;
        refresh(entry);
    }

    void complete(Entry entry, long id, String answer, String error, EyesOnQuery.Trace trace) {
        entry.id = id;
        entry.answer = answer;
        entry.error = error;
        entry.searchKey = trace == null ? null : trace.searchKey();
        entry.unsavedTrace = id <= 0 ? trace : null;
        entry.pending = false;
        busy = false;
        send.setEnabled(ready);
        refresh(entry);
    }

    void showNotice(String message) {
        notice.setText(message);
        notice.setVisibility(message == null || message.isBlank() ? GONE : VISIBLE);
    }

    private void refresh(Entry entry) {
        boolean following = transcript.getLastVisiblePosition() >= entries.size() - 1 && !transcript.isPressed();
        for (int i = 0; i < transcript.getChildCount(); i++) {
            BubbleRow row = (BubbleRow) transcript.getChildAt(i);
            if (row.entry == entry) {
                row.bindAnswer(entry);
                if (following && row.getBottom() > transcript.getHeight()) {
                    transcript.setSelection(entries.size() - 1);
                }
                return;
            }
        }
    }

    private void submit() {
        if (ready && !busy) onSend.accept(question.getText().toString().trim(), replyTo);
    }

    private void setReply(Entry entry) {
        replyTo = entry;
        if (entry == null) {
            quoteBar.setVisibility(GONE);
            return;
        }
        showNotice(null);
        quote.setText("Reply · current frame\n" + entry.answer);
        quoteBar.setVisibility(VISIBLE);
        question.requestFocus();
    }

    private final class Transcript extends BaseAdapter {
        @Override public int getCount() { return entries.size(); }
        @Override public Entry getItem(int position) { return entries.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            BubbleRow row = convertView instanceof BubbleRow cached ? cached : new BubbleRow();
            row.bind(getItem(position));
            return row;
        }
    }

    private final class BubbleRow extends LinearLayout {
        private final TextView sentText;
        private final TextView answerText;
        private Entry entry;

        BubbleRow() {
            super(EyesOnChatView.this.getContext());
            Context context = getContext();
            setOrientation(VERTICAL);
            setPadding(0, dp(context, 6), 0, dp(context, 5));
            sentText = text(context, "", 16, colors.fg);
            configureBubble(sentText, colors.sent);
            LayoutParams outgoing = new LayoutParams(-2, -2);
            outgoing.gravity = Gravity.END;
            outgoing.leftMargin = dp(context, 38);
            addView(sentText, outgoing);

            answerText = text(context, "", 16, colors.fg);
            configureBubble(answerText, colors.surface);
            LayoutParams incoming = new LayoutParams(-2, -2);
            incoming.gravity = Gravity.START;
            incoming.topMargin = dp(context, 6);
            incoming.rightMargin = dp(context, 38);
            addView(answerText, incoming);
            answerText.setOnClickListener(view -> {
                if (entry.hasDetails()) onDetails.accept(entry);
            });
            answerText.setOnTouchListener(new SwipeReply());
            answerText.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(view, info);
                    if (entry != null && entry.canReply()) {
                        info.addAction(new AccessibilityNodeInfo.AccessibilityAction(REPLY_ACTION, "Reply with current frame"));
                    }
                }

                @Override public boolean performAccessibilityAction(View view, int action, Bundle args) {
                    if (action == REPLY_ACTION && entry != null && entry.canReply() && !busy) {
                        setReply(entry);
                        return true;
                    }
                    return super.performAccessibilityAction(view, action, args);
                }
            });
        }

        private void configureBubble(TextView view, int color) {
            Context context = getContext();
            view.setPadding(dp(context, 13), dp(context, 9), dp(context, 13), dp(context, 9));
            view.setBackground(shape(context, color, 16));
            view.setLineSpacing(dp(context, 2), 1);
        }

        void bind(Entry entry) {
            answerText.animate().cancel();
            answerText.setTranslationX(0);
            this.entry = entry;
            sentText.setText(entry.replyTo == null ? entry.question : "↳ "
                    + TextUtils.ellipsize(entry.replyTo.answer.replace('\n', ' '), sentText.getPaint(),
                            dp(getContext(), 210), TextUtils.TruncateAt.END) + "\n" + entry.question);
            bindAnswer(entry);
        }

        void bindAnswer(Entry entry) {
            answerText.setTextColor(entry.error != null ? colors.error
                    : entry.answer.isEmpty() ? colors.dim : colors.fg);
            answerText.setText(entry.error != null ? entry.error
                    : entry.answer.isEmpty() && entry.pending ? entry.status : entry.answer);
            answerText.setClickable(entry.hasDetails());
            answerText.setFocusable(entry.canReply());
        }

        private final class SwipeReply implements View.OnTouchListener {
            private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
            private float downX, downY;
            private boolean sliding;

            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX();
                        downY = event.getRawY();
                        sliding = false;
                        break;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        if (!sliding && entry.canReply() && !busy && Math.abs(dx) > slop
                                && Math.abs(dx) > 1.4f * Math.abs(dy)) {
                            sliding = true;
                            view.getParent().requestDisallowInterceptTouchEvent(true);
                            view.setPressed(false);
                            view.cancelLongPress();
                        }
                        if (sliding) {
                            float limit = dp(getContext(), 58);
                            view.setTranslationX(Math.max(-limit, Math.min(limit, dx * .62f)));
                            return true;
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (sliding) {
                            sliding = false;
                            view.animate().translationX(0).setDuration(130).start();
                            view.getParent().requestDisallowInterceptTouchEvent(false);
                            if (event.getActionMasked() == MotionEvent.ACTION_UP
                                    && Math.abs(event.getRawX() - downX) >= dp(getContext(), 53)) {
                                setReply(entry);
                            }
                            return true;
                        }
                        break;
                    default:
                        break;
                }
                return false;
            }
        }
    }

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable shape(Context context, int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(context, radius));
        return background;
    }

    static TextView text(Context context, CharSequence value, int size, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    static Button button(Context context, String label, int background, int textColor) {
        Button view = new Button(context);
        view.setText(label);
        view.setAllCaps(false);
        view.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                new int[]{0xff77867f, textColor}));
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setPadding(dp(context, 9), 0, dp(context, 9), 0);
        view.setBackground(shape(context, background, 15));
        return view;
    }
}
