package org.eyeson.inputbridge;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Time constraints stated in the question take precedence over the model's routing hints. */
final class EyesOnQueryTime {
    private static final Pattern PRESENT = Pattern.compile(
            "\\b(?:right now|currently|live (?:view|frame)|now)\\b|지금|현재", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAST = Pattern.compile(
            "\\b(?:did (?:you|i) (?:see|show|notice)|have (?:you|i) (?:seen|shown)|was there|remember seeing"
            + "|earlier|previously|in the past|before|recently|ago)\\b|아까|방금|예전에|이전에|과거|봤어|봤던|봤는지|보였|있었",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPARISON = Pattern.compile(
            "\\b(?:compar\\w*|differ\\w*|chang\\w*|versus|vs|both|between|still|before and after"
            + "|first and last|two (?:frames|images|views|observations))\\b|비교|달라졌|바뀌었|전후|둘 다|두 장",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SAVED_OBSERVATION_TIME = Pattern.compile(
            "^\\s*(?:when|what (?:time|date|day)|on what day|how long ago)\\s+did\\s+"
            + "(?:you|i|the camera)\\s+(?:last\\s+)?(?:see|spot|notice|capture|record)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final String OBJECT_OR_VIEW =
            "cup|bottle|(?:cell |mobile )?phone|person|observation|image|frame|view|scene|time";
    private static final Pattern EARLIEST = Pattern.compile(
            "\\b(?:earliest|at the beginning|first (?:saw|seen|" + OBJECT_OR_VIEW + "))\\b|처음|최초|가장 오래",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LATEST = Pattern.compile(
            "\\b(?:latest|most recent|last (?:seen|saw|see|spot|notice|capture|record|" + OBJECT_OR_VIEW + "))\\b|가장 최근|마지막|최신",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PREVIOUS = Pattern.compile(
            "\\b(?:previous (?:" + OBJECT_OR_VIEW + ")|second[- ]most[- ]recent)\\b|두 번째로 최근",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TODAY = Pattern.compile("\\btoday\\b|오늘", Pattern.CASE_INSENSITIVE);
    private static final Pattern OTHER_DAY = Pattern.compile(
            "\\b(?:yesterday|tomorrow|last night)\\b|어제|그제|내일", Pattern.CASE_INSENSITIVE);
    private static final Pattern FIRST_AND_LAST = Pattern.compile(
            "\\b(?:first|earliest)\\s+and\\s+(?:last|latest)\\b", Pattern.CASE_INSENSITIVE);
    private static final Map<String, Pattern> OBJECT_NAMES = Map.of(
            "cell_phone", Pattern.compile("\\b(?:(?:cell|mobile)[ _-]phones?|phones?|smartphones?|iphones?)\\b"
                    + "|휴대폰|핸드폰|스마트폰|아이폰|폰(?=\\s|[을를이은과도]|$)", Pattern.CASE_INSENSITIVE),
            "cup", Pattern.compile("\\b(?:cups?|mugs?)\\b|컵|머그", Pattern.CASE_INSENSITIVE),
            "bottle", Pattern.compile("\\bbottles?\\b|물병|생수병|음료병", Pattern.CASE_INSENSITIVE),
            "person", Pattern.compile("\\b(?:person|people)\\b|사람", Pattern.CASE_INSENSITIVE));
    private static final String EN_DURATION = "([0-9]{1,8}|a|an|one|two|three|four|five|six|seven|eight"
            + "|nine|ten|fifteen|twenty|thirty|sixty)\\s*(seconds?|secs?|minutes?|mins?|hours?|hrs?|days?)";
    private static final Pattern EN_WINDOW = Pattern.compile(
            "\\b(?:within\\s+(?:the\\s+)?(?:(?:last|past)\\s+)?|(?:last|past)\\s+)"
            + EN_DURATION + "\\b|\\b" + EN_DURATION + "\\s+ago\\b", Pattern.CASE_INSENSITIVE);
    private static final String KO_DURATION = "([0-9]{1,8}|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열)\\s*(초|분|시간|일)";
    private static final Pattern KO_WINDOW = Pattern.compile(
            "(?:최근|지난|과거|직전)\\s*" + KO_DURATION + "|" + KO_DURATION + "\\s*(?:이내|동안|전)");

    private EyesOnQueryTime() {}

    static boolean todayOnly(String question) {
        return TODAY.matcher(question).find() && !OTHER_DAY.matcher(question).find();
    }

    static boolean todayEndpoints(String question) {
        return todayOnly(question) && !PRESENT.matcher(question).find()
                && (FIRST_AND_LAST.matcher(question).find()
                    || (EARLIEST.matcher(question).find() && LATEST.matcher(question).find()));
    }

    static String todayComparisonClass(String question) {
        return todayEndpoints(question) ? singleMentionedClass(question) : null;
    }

    static String savedObservationTimeClass(String question) {
        return SAVED_OBSERVATION_TIME.matcher(question).find() ? singleMentionedClass(question) : null;
    }

    private static String singleMentionedClass(String question) {
        String subject = null;
        for (Map.Entry<String, Pattern> entry : OBJECT_NAMES.entrySet()) {
            if (!entry.getValue().matcher(question).find()) continue;
            if (subject != null) return null;
            subject = entry.getKey();
        }
        return subject;
    }

    static String savedRoute(String question, long ageSeconds) {
        if (PRESENT.matcher(question).find() || COMPARISON.matcher(question).find()) return null;
        boolean earliest = EARLIEST.matcher(question).find();
        boolean latest = LATEST.matcher(question).find();
        boolean previous = PREVIOUS.matcher(question).find();
        if ((earliest && latest) || (previous && (earliest || latest))) return null;
        if (earliest) return "earliest";
        if (latest) return "latest";
        if (previous) return "previous";
        return ageSeconds > 0 || todayOnly(question) || PAST.matcher(question).find()
                || SAVED_OBSERVATION_TIME.matcher(question).find() ? "best" : null;
    }

    static long ageSeconds(String question) {
        return Math.max(durationSeconds(EN_WINDOW.matcher(question)), durationSeconds(KO_WINDOW.matcher(question)));
    }

    private static long durationSeconds(Matcher window) {
        long seconds = 0;
        while (window.find()) {
            int group = window.group(1) == null ? 3 : 1;
            String amount = window.group(group).toLowerCase(Locale.ROOT);
            String unit = window.group(group + 1).toLowerCase(Locale.ROOT);
            long count = switch (amount) {
                case "a", "an", "one", "한" -> 1;
                case "two", "두" -> 2;
                case "three", "세" -> 3;
                case "four", "네" -> 4;
                case "five", "다섯" -> 5;
                case "six", "여섯" -> 6;
                case "seven", "일곱" -> 7;
                case "eight", "여덟" -> 8;
                case "nine", "아홉" -> 9;
                case "ten", "열" -> 10;
                case "fifteen" -> 15;
                case "twenty" -> 20;
                case "thirty" -> 30;
                case "sixty" -> 60;
                default -> Long.parseLong(amount);
            };
            long scale = switch (unit) {
                case "minute", "minutes", "min", "mins", "분" -> 60;
                case "hour", "hours", "hr", "hrs", "시간" -> 3600;
                case "day", "days", "일" -> 86400;
                default -> 1;
            };
            seconds = Math.max(seconds, count * scale);
        }
        return seconds;
    }
}
