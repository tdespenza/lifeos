package com.lifeos.grpc.document.v1;

import java.util.regex.Pattern;

/** Date forms and leading dependencies shared by evidence reconstruction and assertion matching. */
public final class DocumentDateEvidence {

    private static final String MONTH =
            "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?"
                    + "|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\.?";
    private static final String DAY = "\\d{1,2}(?:st|nd|rd|th)?";
    public static final String VALUE = "(?:" + MONTH + "\\h+" + DAY + "(?:(?:,\\h*|\\h+)\\d{4})?+"
            + "|" + DAY + "\\h+" + MONTH + "(?:\\h+\\d{4})?+"
            + "|\\d{4}-\\d{2}-\\d{2}|\\d{1,2}/\\d{1,2}/\\d{4})(?![\\p{L}\\p{N}/-])";

    public static final Pattern REFERRING_DATE = Pattern.compile("^(?:it is|the date is|"
            + "(?<renewal>the (?:new|renewal|renewed) term (?:starts|begins) on))\\s+(?<value>" + VALUE + ")",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    public static final Pattern CORRECTION = Pattern.compile("^correction:\\s*", Pattern.CASE_INSENSITIVE);

    private DocumentDateEvidence() {}
}
