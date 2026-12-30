package me.you.staffcore;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class TimeParser {
    private static final Pattern DURATION = Pattern.compile("^(\\d+)([smhdw])$", Pattern.CASE_INSENSITIVE);

    private TimeParser() {
    }

    static long parseMillis(String input) {
        Matcher matcher = DURATION.matcher(input);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Duration must use s, m, h, d, or w (for example 30m).");
        }
        long amount = Long.parseLong(matcher.group(1));
        long multiplier = switch (matcher.group(2).toLowerCase(Locale.ROOT)) {
            case "s" -> 1_000L;
            case "m" -> 60_000L;
            case "h" -> 3_600_000L;
            case "d" -> 86_400_000L;
            case "w" -> 604_800_000L;
            default -> throw new IllegalArgumentException("Unsupported duration.");
        };
        return Math.multiplyExact(amount, multiplier);
    }
}
