package me.hyunseob.droidpod.browser;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.IsoFields;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;

/** Owner-only prompt data. Site strings are always plain text, never markup or commands. */
public record BrowserDialog(String kind, String origin, String message, String value,
                            List<String> labels, List<Integer> selected, boolean multiple,
                            String min, String max, double step) {
    public BrowserDialog(String kind, String origin, String message, String value) {
        this(kind, origin, message, value, List.of(), List.of(), false, "", "", 0);
    }

    @Override public String toString() { return "BrowserDialog[" + kind + "]"; }

    boolean bounded() {
        if (labels.size() > 2000 || value.length() > 8192 || message.length() > 16384 || origin.length() > 8192) return false;
        int left = 64000;
        for (String label : labels) if ((left -= label.length()) < 0) return false;
        return true;
    }

    public static BrowserDialog picker(String kind, double current, double min, double max, double step) {
        return new BrowserDialog(kind, "", "", format(kind, current), List.of(), List.of(), false,
                format(kind, min), format(kind, max), Double.isFinite(step) && step > 0 ? step : 0);
    }

    private static final YearMonth EPOCH = YearMonth.of(1970, 1);
    static String format(String kind, double value) {
        if (!Double.isFinite(value)) return "";
        try {
            long ms = (long) value;
            LocalDateTime date = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC);
            return switch (kind) {
                case "date" -> date.toLocalDate().toString();
                case "datetime-local" -> date.toString();
                case "month" -> EPOCH.plusMonths(ms).toString();
                case "time" -> LocalTime.ofNanoOfDay(Math.multiplyExact(ms, 1_000_000)).toString();
                case "week" -> String.format(Locale.ROOT, "%04d-W%02d", date.get(IsoFields.WEEK_BASED_YEAR),
                        date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
                default -> "";
            };
        } catch (RuntimeException invalid) { return ""; }
    }

    /** Chromium uses UTC milliseconds except for time (since midnight) and month (since Jan 1970). */
    public double number(String text) {
        return switch (kind) {
            case "date" -> LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
            case "week" -> LocalDate.parse(text + "-1", DateTimeFormatter.ISO_WEEK_DATE)
                    .atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
            case "datetime-local" -> LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli();
            case "time" -> LocalTime.parse(text).toNanoOfDay() / 1_000_000;
            case "month" -> EPOCH.until(YearMonth.parse(text), ChronoUnit.MONTHS);
            case "color" -> 0xff000000 | Integer.parseInt(text.substring(1), 16);
            default -> throw new IllegalArgumentException();
        };
    }

    public int[] rows(String text) {
        if (text.isEmpty() && multiple) return new int[0];
        String[] values = text.split(",", -1);
        if (!multiple && values.length != 1 || values.length > labels.size()) throw new IllegalArgumentException();
        int[] rows = new int[values.length];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = Integer.parseInt(values[i]);
            if (rows[i] < 0 || rows[i] >= labels.size() || i > 0 && rows[i] <= rows[i - 1]) {
                throw new IllegalArgumentException();
            }
        }
        return rows;
    }

    public boolean valid(String text) {
        if (text == null || text.length() > 16384) return false;
        try {
            switch (kind) {
                case "select" -> rows(text);
                case "context" -> { return text.equals("image") && !value.isEmpty(); }
                case "color" -> { return text.matches("#[a-fA-F0-9]{6}"); }
                case "prompt" -> { return true; }
                case "confirm", "alert", "download", "print" -> { return text.isEmpty(); }
                default -> {
                    double n = number(text);
                    if (!format(kind, n).equals(text) && !kind.equals("time") && !kind.equals("datetime-local")) return false;
                    if (!min.isEmpty() && !max.isEmpty() && kind.equals("time") && number(min) > number(max)) {
                        if (n < number(min) && n > number(max)) return false;
                    } else if (!min.isEmpty() && n < number(min) || !max.isEmpty() && n > number(max)) return false;
                    double base = !min.isEmpty() ? number(min) : !value.isEmpty() ? number(value)
                            : kind.equals("week") ? -259200000 : 0;
                    return step == 0 || Math.abs(Math.IEEEremainder(n - base, step)) < 0.0001;
                }
            }
            return true;
        } catch (RuntimeException invalid) { return false; }
    }
}
