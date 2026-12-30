package io.github.sarkarn.kheya.util;

/** Turns errors into text short enough for the FAILURE_REASON columns. */
public final class ErrorMessages {

    /** Matches the FAILURE_REASON column size, with room to spare. */
    public static final int MAX_LENGTH = 3500;

    private ErrorMessages() {
    }

    public static String describe(Throwable error) {
        return error == null ? null : truncate(error.toString());
    }

    /** "1 record failed" / "3 records failed". */
    public static String failedRecords(long count) {
        return count + (count == 1 ? " record failed" : " records failed");
    }

    public static String truncate(String text) {
        if (text == null || text.length() <= MAX_LENGTH) {
            return text;
        }
        return text.substring(0, MAX_LENGTH);
    }
}
