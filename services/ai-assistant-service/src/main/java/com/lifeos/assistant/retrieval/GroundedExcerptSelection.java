package com.lifeos.assistant.retrieval;

import java.text.BreakIterator;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Selects intact passages from bounded, verified text. Term matches establish relevance only. */
final class GroundedExcerptSelection {

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern QUESTION_FRAMING = Pattern.compile(
            "\\b(?:did i (?:write|note|say)|do my documents say|how (?:much(?: money)?|many)|what amount)\\b");
    private static final Pattern BUDGET_PHRASE = Pattern.compile(
            "\\b(?:set aside|spending (?:plan|limit)|cost estimate)\\b");
    private static final Pattern DATE = Pattern.compile(
            "\\b(?:(?:january|february|march|april|may|june|july|august|september|october|november|december)"
                    + "\\s+\\d{1,2}(?:st|nd|rd|th)?|\\d{4}-\\d{2}-\\d{2})\\b");
    private static final Set<String> FILLER = Set.of(
            "a", "an", "the", "what", "which", "who", "why", "how", "is", "was", "are", "were",
            "do", "does", "did", "can", "could", "would", "will", "be", "been", "has", "have", "had",
            "you", "please", "tell", "me", "my", "i", "we", "our", "it", "its", "s", "about", "of", "in", "on", "to",
            "for", "and");

    private final Set<String> topics;
    private final boolean requiresDate;

    GroundedExcerptSelection(String question) {
        topics = terms(QUESTION_FRAMING.matcher(normalize(question)).replaceAll(" "));
        topics.removeAll(FILLER);
        requiresDate = topics.remove("date");
    }

    List<String> matchingPassages(String text) {
        if (topics.isEmpty()) {
            return List.of();
        }
        var matches = new ArrayList<String>();
        var sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        int start = sentences.first();
        for (int end = sentences.next(); end != BreakIterator.DONE; end = sentences.next()) {
            String passage = text.substring(start, end).strip();
            String normalized = normalize(passage);
            if ((!requiresDate || DATE.matcher(normalized).find()) && terms(normalized).containsAll(topics)) {
                matches.add(passage);
            }
            start = end;
        }
        return matches;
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
