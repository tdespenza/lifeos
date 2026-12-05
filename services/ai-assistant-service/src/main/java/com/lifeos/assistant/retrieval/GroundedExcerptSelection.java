package com.lifeos.assistant.retrieval;

import java.text.BreakIterator;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Finds a requested fact in verified text before deciding whether its quotation fits. */
final class GroundedExcerptSelection {

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern QUESTION_FRAMING = Pattern.compile(
            "\\b(?:did i (?:write|note|say)|do my documents say|can i (?:find|locate)|how (?:much(?: money)?|many)|what amount)\\b");
    private static final Pattern BUDGET_PHRASE = Pattern.compile(
            "\\b(?:set aside|spending (?:plan|limit)|cost estimate)\\b");
    private static final Set<String> FILLER = Set.of(
            "a", "an", "the", "what", "which", "who", "where", "why", "how", "is", "was", "are", "were",
            "do", "does", "did", "can", "could", "would", "will", "be", "been", "has", "have", "had",
            "you", "please", "tell", "me", "my", "i", "we", "our", "it", "its", "s", "about", "of", "in", "on", "to",
            "for", "and");
    private static final String DATE_VALUE =
            "(?:(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?"
                    + "|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\.?\\h+\\d{1,2}"
                    + "(?:st|nd|rd|th)?(?:(?:,\\h*|\\h+)\\d{4})?+|\\d{4}-\\d{2}-\\d{2}"
                    + "|\\d{1,2}/\\d{1,2}/\\d{4})(?![\\p{L}\\p{N}/-])";
    private static final String NUMBER = "\\d+(?:,\\d{3})*(?:\\.\\d+)?";
    private static final String QUANTITY = "(?:[$€£]\\h*" + NUMBER + "|" + NUMBER
            + "\\h+(?:US dollars?|credits?|dollars?|euros?|pounds?|yen|cents?|USD|EUR|GBP|JPY|"
            + "hours?|days?|weeks?|months?|years?|people|items?|units?))(?![\\p{L}\\p{N}]|[.,]\\d)";
    private static final String FIELD = ":\\s*";
    private static final String SUBJECT = "^[^:,.!?;]+?";
    private static final Pattern DATE_ANCHOR = pattern(
            "(?:\\bis\\s+(?:set|confirmed|scheduled|recorded|documented|fixed)(?:[.!])?$)");
    private static final Pattern DATE_CONTINUATION = pattern("^(?:it is|the date is|"
            + "(?<renewal>the (?:new|renewal|renewed) term (?:starts|begins) on))\\s+" + DATE_VALUE);
    private static final Pattern DATE_REFERENCE_NOTE = pattern(
            "^\\h+(?:see|refer to|archived correspondence|archived records)\\b");
    private static final Pattern CLAUSE_JOIN = pattern("\\b(?:and|but|or|while|although)\\b");
    private static final Pattern QUALIFIER = pattern(
            "\\b(?:not|never|unconfirmed|unknown|tentative|proposed|estimated|subject to change|"
                    + "if|unless|instead|rather than|to be confirmed)\\b");

    private enum Fact {
        DATE(FIELD + "|\\s+(?:is(?: (?:due|set|scheduled) (?:for|on))?|falls on"
                + "|(?:will renew|renews|renewed) on)\\s+", DATE_VALUE),
        LOCATION("\\s+location" + FIELD + "|\\s+(?:(?:is|are|was|were)(?: (?:located|stored|kept))?|can be found)"
                + "\\s+(?:in|at|on|inside|under|beside|near)\\s+", "[^.!?;]+"),
        AMOUNT(FIELD + "|\\s+(?:(?:is|was)(?: set at)?|totals|amounts to)\\s+", QUANTITY),
        FIELD_VALUE(FIELD, "[^.!?;]+");

        private final Pattern assertion;

        Fact(String relation, String value) {
            assertion = pattern(SUBJECT + "(?:" + relation + ")(?<value>" + value + ")");
        }
    }

    private final Set<String> topics;
    private final Fact fact;

    GroundedExcerptSelection(String question) {
        String normalized = normalize(question);
        Set<String> questionTerms = terms(normalized);
        topics = terms(QUESTION_FRAMING.matcher(normalized).replaceAll(" "));
        topics.removeAll(FILLER);
        boolean date = topics.remove("date");
        if (questionTerms.contains("where")) {
            fact = Fact.LOCATION;
        } else if (date) {
            fact = Fact.DATE;
        } else if (topics.contains("budget") || normalized.startsWith("how much ")
                || normalized.startsWith("how many ")) {
            fact = Fact.AMOUNT;
        } else {
            fact = Fact.FIELD_VALUE;
        }
    }

    Selection select(String text, int maxCharacters, Set<String> cited) {
        if (topics.isEmpty()) {
            return new Selection(null, null, false);
        }
        var sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        int anchorStart = -1;
        boolean supported = false;
        int start = sentences.first();
        for (int end = sentences.next(); end != BreakIterator.DONE; end = sentences.next()) {
            String leadingTrimmed = text.substring(start, end).stripLeading();
            int sentenceStart = end - leadingTrimmed.length();
            String sentence = leadingTrimmed.stripTrailing();
            start = end;
            String passage = sentence;
            int factEnd = supportingEnd(sentence);
            if (factEnd < 0 && anchorStart >= 0 && !QUALIFIER.matcher(sentence).find()) {
                var continuation = DATE_CONTINUATION.matcher(sentence);
                if (continuation.find() && (continuation.group("renewal") == null || topics.contains("renew"))) {
                    passage = text.substring(anchorStart, sentenceStart + sentence.length());
                    factEnd = sentenceStart - anchorStart + continuation.end();
                }
            }
            if (factEnd >= 0 && !cited.contains(passage)) {
                supported = true;
                if (passage.length() <= maxCharacters) {
                    return new Selection(passage, passage, true);
                }
                // A detached reference note can be omitted. A value match alone does not bound its assertion.
                if (fact == Fact.DATE && factEnd < maxCharacters
                        && DATE_REFERENCE_NOTE.matcher(passage).region(factEnd, passage.length()).lookingAt()) {
                    return new Selection(passage.substring(0, factEnd) + "…", passage, true);
                }
            }
            anchorStart = fact == Fact.DATE && factEnd < 0 && DATE_ANCHOR.matcher(sentence).find()
                    && isTopicClause(sentence) && !QUALIFIER.matcher(sentence).find() ? sentenceStart : -1;
        }
        return new Selection(null, null, supported);
    }

    private int supportingEnd(String sentence) {
        if (QUALIFIER.matcher(sentence).find()) {
            return -1;
        }
        var assertion = fact.assertion.matcher(sentence);
        if (!assertion.find()) {
            return -1;
        }
        // Renewal verbs can supply the topic themselves, as in "The agreement renews on …".
        return isTopicClause(sentence.substring(0, assertion.start("value"))) ? assertion.end("value") : -1;
    }

    private boolean isTopicClause(String anchor) {
        return !CLAUSE_JOIN.matcher(anchor).find() && terms(normalize(anchor)).containsAll(topics);
    }

    record Selection(String passage, String original, boolean supported) {}

    private static Pattern pattern(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static Set<String> terms(String text) {
        var terms = new HashSet<String>();
        var words = WORD.matcher(BUDGET_PHRASE.matcher(text).replaceAll("budget"));
        while (words.find()) {
            terms.add(switch (words.group()) {
                case "budgeted", "budgets", "budgeting", "cost", "costs", "spending",
                        "expense", "expenses", "allocated", "allocation" -> "budget";
                case "renews", "renewed", "renewing", "renewal", "renewals" -> "renew";
                case "when", "deadline", "dates" -> "date";
                default -> words.group();
            });
        }
        return terms;
    }
}
