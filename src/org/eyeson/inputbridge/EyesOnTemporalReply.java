package org.eyeson.inputbridge;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Uses the prompt's time labels when the model falls back to naming pictures by order. */
final class EyesOnTemporalReply implements Consumer<String> {
    private static final String EN_VIEWS = "image|picture|photo|frame|view|scene";
    private static final Pattern EN_VIEW = Pattern.compile(EN_VIEWS, Pattern.CASE_INSENSITIVE);
    private static final Pattern EN_REFERENCE = Pattern.compile(
            "\\b(?:(?<place>in|from)\\s+)?(?:(?<article>the)\\s+)?"
            + "(?:(?<order>first|second)\\s+(?<noun>" + EN_VIEWS
            + "|cup|bottle|(?:smart|cell |mobile )?phone|person|device|object|one)|(?:" + EN_VIEWS
            + ")\\s*#?(?<number>[12]))\\b", Pattern.CASE_INSENSITIVE);
    private static final String KO_VIEWS = "이미지|사진|프레임|장면";
    private static final String KO_OBJECTS = "컵|병|휴대폰|핸드폰|스마트폰|사람|물건";
    private static final Pattern KO_VIEW = Pattern.compile(KO_VIEWS);
    private static final Pattern KO_REFERENCE = Pattern.compile(
            "(?:(?<order>첫\\s*번째|두\\s*번째|1\\s*번(?:째)?|2\\s*번(?:째)?|첫째|둘째|첫)\\s*"
            + "(?<noun>" + KO_VIEWS + "|" + KO_OBJECTS + ")|(?:" + KO_VIEWS + ")\\s*(?<number>[12])(?:\\s*번)?"
            + "|(?<previous>이전(?:에)?|전에|아까)\\s*(?:봤던|본|보였던)\\s*(?<object>" + KO_OBJECTS + "))");
    private static final Pattern CLAUSE_END = Pattern.compile("[,.;!?。！？、\\n]");
    private static final Pattern METADATA = Pattern.compile(
            "^\\s*(?:[-*]\\s*)?(?:Image|Frame)\\s+[12]\\s+time label\\s*:", Pattern.CASE_INSENSITIVE);

    private final String question;
    private final List<String> labels;
    private final boolean korean;
    private final boolean timeRequested;
    private final Consumer<String> output;
    private final List<Pattern> labelPatterns;
    private final boolean[] labelsSpoken = new boolean[2];
    private final StringBuilder pending = new StringBuilder();

    private boolean checkingEcho = true;
    private boolean skipMetadata;
    private boolean answerStarted;
    private int namedScene = -1;

    EyesOnTemporalReply(String question, List<String> labels, boolean korean, boolean timeRequested,
            Consumer<String> output) {
        this.question = question.trim();
        this.labels = labels;
        this.korean = korean;
        this.timeRequested = timeRequested;
        this.output = output;
        this.labelPatterns = labels.stream().map(label -> Pattern.compile(
                "(?<![\\p{L}\\p{N}])" + Pattern.quote(label) + (korean ? "" : "(?![\\p{L}\\p{N}])"),
                Pattern.CASE_INSENSITIVE)).collect(java.util.stream.Collectors.toList());
    }

    @Override public void accept(String token) {
        pending.append(token);
        if (checkingEcho) {
            String beginning = trimLeading(pending);
            if (beginning.length() < question.length() && question.startsWith(beginning)) return;
            if (beginning.startsWith(question)) {
                int end = pending.length() - beginning.length() + question.length();
                pending.delete(0, end);
                while (pending.length() != 0 && Character.isWhitespace(pending.charAt(0))) {
                    pending.deleteCharAt(0);
                }
            }
            checkingEcho = false;
        }
        Matcher boundaries = CLAUSE_END.matcher(pending);
        int start = 0;
        while (boundaries.find()) {
            emit(pending.substring(start, boundaries.end()), boundaries.group().charAt(0));
            start = boundaries.end();
        }
        pending.delete(0, start);
    }

    void finish() {
        if (pending.length() != 0 && !pending.toString().trim().equals(question)) emit(pending.toString(), '\n');
        pending.setLength(0);
        if (timeRequested && answerStarted && (!labelsSpoken[0] || !labelsSpoken[1])) {
            String when = labels.get(1).equals("now") ? " is visible " : " was visible ";
            output.accept(korean ? "\n비교한 시점은 " + labels.get(0) + "과 " + labels.get(1) + "이에요."
                    : "\nI compared what was visible " + labels.get(0) + " with what" + when + labels.get(1) + ".");
        }
    }

    private void emit(String clause, char boundary) {
        if (skipMetadata || METADATA.matcher(clause).find()) {
            skipMetadata = boundary != '\n';
            return;
        }
        updateNamedScene(clause, false);
        String formatted = substitute(clause, EN_REFERENCE, false);
        if (korean) formatted = substitute(formatted, KO_REFERENCE, true);
        else formatted = formatted.replaceFirst("(?i)^(\\s*)(?:on|at) around\\b", "$1Around");
        updateNamedScene(formatted, true);
        if (boundary == '.' || boundary == '?' || boundary == '!' || boundary == '\n'
                || boundary == '。' || boundary == '！' || boundary == '？') namedScene = -1;
        if (!answerStarted) {
            formatted = trimLeading(formatted);
            if (formatted.isEmpty()) return;
            answerStarted = true;
        }
        output.accept(formatted);
    }

    private static String trimLeading(CharSequence text) {
        int start = 0;
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
        return text.subSequence(start, text.length()).toString();
    }

    private void updateNamedScene(String segment, boolean willDisplay) {
        int last = -1;
        for (int index = 0; index < labelPatterns.size(); index++) {
            Matcher mentions = labelPatterns.get(index).matcher(segment);
            while (mentions.find()) {
                if (willDisplay) labelsSpoken[index] = true;
                if (mentions.start() > last) {
                    last = mentions.start();
                    namedScene = index;
                }
            }
        }
    }

    private String substitute(String text, Pattern pattern, boolean koreanPattern) {
        Matcher references = pattern.matcher(text);
        StringBuffer formatted = new StringBuffer();
        while (references.find()) {
            String reference = koreanPattern ? koreanReference(references) : englishReference(references);
            references.appendReplacement(formatted, Matcher.quoteReplacement(reference));
        }
        references.appendTail(formatted);
        return formatted.toString();
    }

    private String englishReference(Matcher match) {
        String ordinal = match.group("order");
        int index = "2".equals(match.group("number")) || "second".equalsIgnoreCase(ordinal) ? 1 : 0;
        String label = labels.get(index);
        String description = label.equals("now") ? "visible now" : "seen " + label;
        String noun = match.group("noun");
        String article = match.group("article");
        boolean upper = Character.isUpperCase(match.group().charAt(0));
        String replacement;
        if (noun == null || EN_VIEW.matcher(noun).matches()) {
            replacement = korean ? label : match.group("place") != null && !upper ? description : label;
        } else {
            replacement = (article == null ? "" : article.toLowerCase(Locale.ROOT) + " ")
                    + noun + (namedScene == index ? "" : " " + description);
        }
        return upper ? Character.toUpperCase(replacement.charAt(0)) + replacement.substring(1) : replacement;
    }

    private String koreanReference(Matcher match) {
        String noun = match.group("noun");
        String ordinal = match.group("order");
        boolean second = "2".equals(match.group("number")) || ordinal != null
                && (ordinal.startsWith("두") || ordinal.startsWith("둘") || ordinal.startsWith("2"));
        int index = second ? 1 : 0;
        if (match.group("previous") != null) {
            int live = labels.indexOf("지금");
            if (live < 0) return match.group();
            index = 1 - live;
            noun = match.group("object");
        }
        String label = labels.get(index);
        if (noun == null || KO_VIEW.matcher(noun).matches()) noun = "장면";
        if (label.equals("지금")) return "지금 보이는 " + noun;
        if (label.contains("시각 미상")) return "저장한 장면에서 본 " + noun;
        return label + " 본 " + noun;
    }
}
