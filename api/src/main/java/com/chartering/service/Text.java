package com.chartering.service;

/**
 * The handful of string checks every layer needs, in one place.
 *
 * <p>These used to be private copies in about thirty classes. The copies were not all the same,
 * and the differences are kept rather than smoothed over, because each caller was written against
 * its own:
 *
 * <ul>
 *   <li>{@link #trimToNull} trims, {@link #stripToNull} strips (which also removes Unicode
 *       whitespace such as a non-breaking space pasted from a web page), and {@link #blankToNull}
 *       keeps the value exactly as given. Folding them into one would change what is stored.</li>
 *   <li>{@link #abbreviate} ends in a single ellipsis character. A caller that ended in three dots
 *       kept its own copy.</li>
 * </ul>
 */
public final class Text {

    private Text() {
    }

    /** Has something other than whitespace in it. */
    public static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    /** Null, empty or only whitespace. */
    public static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** Null when blank, otherwise trimmed. */
    public static String trimToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }

    /** Null when blank, otherwise stripped of leading and trailing whitespace, Unicode included. */
    public static String stripToNull(String s) {
        return isBlank(s) ? null : s.strip();
    }

    /** Null when blank, otherwise the value untouched. */
    public static String blankToNull(String s) {
        return isBlank(s) ? null : s;
    }

    /** Empty when null, otherwise stripped. A blank value comes back empty. */
    public static String stripToEmpty(String s) {
        return s == null ? "" : s.strip();
    }

    /** At most {@code max} characters, cut without a marker. Null stays null. */
    public static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * One line of at most 300 characters, for a log line or an error naming what a server said:
     * whitespace runs collapsed, an ellipsis where it was cut, and empty rather than null.
     */
    public static String abbreviate(String s) {
        if (s == null) return "";
        String flat = s.replaceAll("\\s+", " ").strip();
        return flat.length() <= 300 ? flat : flat.substring(0, 300) + "…";
    }
}
