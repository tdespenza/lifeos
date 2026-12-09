package com.lifeos.assistant.retrieval;

import com.lifeos.grpc.document.v1.DocumentDateEvidence;
import java.text.BreakIterator;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    private static final String NUMBER = "\\d+(?:,\\d{3})*(?:\\.\\d+)?";
    private static final String QUANTITY = "(?:[$€£]\\h*" + NUMBER + "|" + NUMBER
            + "\\h+(?:US dollars?|credits?|dollars?|euros?|pounds?|yen|cents?|USD|EUR|GBP|JPY|"
            + "hours?|days?|weeks?|months?|years?|people|items?|units?))(?![\\p{L}\\p{N}]|[.,]\\d)";
    private static final String FIELD = ":\\s*";
    private static final String SUBJECT = "^(?<subject>[^:,.!?;]+?)";
    private static final Pattern DATE_ANCHOR = pattern(
            "(?:\\b(?:is|was)\\s+(?:set|confirmed|scheduled|recorded|documented|fixed)(?:[.!])?$)");
    private static final Pattern NEXT_DATE = pattern(
            "(?:\\h*[,;]\\h*(?:(?:and|or)\\h+)?|\\h+(?:and|or)\\h+)(?:on\\h+)?(?<value>"
                    + DocumentDateEvidence.VALUE + ")");
    private static final Pattern SCOPE = pattern(
            "^[\\h,]*(?:(?:applies\\h+)?(?:only\\h+)?(?:for|in|to)\\h+|[–—(]\\h*)"
                    + "(?<scope>[\\p{L}\\p{N}][\\p{L}\\p{N}\\h'’-]*)\\)?[.!]?$");
    private static final Pattern SUBJECT_SCOPE = pattern("\\h+(?<qualifier>(?:for|in)\\h+.+)$");
    private static final Pattern CONDITION = pattern("^\\h*(?:if|unless|depending on)\\b");
    private static final Pattern POINTER = pattern("^(?:see|refer to|consult|check|ask)\\b");
    private static final List<String> MONTHS = List.of("jan", "feb", "mar", "apr", "may", "jun",
            "jul", "aug", "sep", "oct", "nov", "dec");
    private static final Pattern CLAUSE_JOIN = pattern("\\b(?:and|but|or|while|although)\\b");
    private static final Pattern QUALIFIER = pattern(
            "\\b(?:not|never|unconfirmed|unknown|tentative|proposed|estimated|subject to change|"
                    + "instead|rather than|to be confirmed)\\b");

    private enum Fact {
        DATE(FIELD + "|\\s+(?:(?:is|was)(?: (?:due|set|scheduled) (?:for|on))?|falls on"
                + "|(?:will renew|renews|renewed) on)\\s+", DocumentDateEvidence.VALUE),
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

    List<Assertion> assertions(String text) {
        if (topics.isEmpty()) {
            return List.of();
        }
        var result = new ArrayList<Assertion>();
        var previous = new HashMap<DateSlot, Assertion>();
        var sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        sentences.setText(text);
        String anchor = "";
        int anchorStart = -1;
        int start = sentences.first();
        for (int end = sentences.next(); end != BreakIterator.DONE; end = sentences.next()) {
            String leadingTrimmed = text.substring(start, end).stripLeading();
            int sentenceStart = end - leadingTrimmed.length();
            String sentence = leadingTrimmed.stripTrailing();
            start = end;
            var correction = DocumentDateEvidence.CORRECTION.matcher(sentence);
            boolean corrected = fact == Fact.DATE && correction.lookingAt();
            String statement = corrected ? sentence.substring(correction.end()) : sentence;
            var value = fact.assertion.matcher(statement);
            boolean qualified = QUALIFIER.matcher(sentence).find();
            if (anchorStart >= 0 && !qualified) {
                var reference = DocumentDateEvidence.REFERRING_DATE.matcher(sentence);
                if (reference.lookingAt() && (reference.group("renewal") == null || topics.contains("renew"))) {
                    addDate(result, previous, text.substring(anchorStart, sentenceStart + sentence.length()),
                            anchor, anchor, sentence, reference.start("value"), reference.end("value"), false);
                }
            }
            if (!qualified && value.lookingAt() && !POINTER.matcher(value.group("value")).lookingAt()) {
                String topic = statement.substring(0, value.start("value"));
                if (fact == Fact.DATE) {
                    addDate(result, previous, sentence, topic, value.group("subject"),
                            statement, value.start("value"), value.end("value"), corrected);
                } else if (isTopicClause(topic)) {
                    result.add(new Assertion(sentence, Map.of(), false, null));
                }
            }
            var confirmation = DATE_ANCHOR.matcher(sentence);
            anchorStart = -1;
            if (fact == Fact.DATE && !qualified && confirmation.find()) {
                anchor = sentence.substring(0, confirmation.start());
                anchorStart = sentenceStart;
            }
        }
        return result;
    }

    private void addDate(List<Assertion> result, Map<DateSlot, Assertion> previous,
            String quote, String topic, String subject, String statement, int start, int end, boolean correction) {
        if (CLAUSE_JOIN.matcher(topic).find()) {
            return;
        }
        var subjectScope = SUBJECT_SCOPE.matcher(subject);
        Set<String> defaultScope = Set.of();
        if (subjectScope.find()) {
            defaultScope = scope(subjectScope.group("qualifier"));
            topic = subject.substring(0, subjectScope.start()) + topic.substring(subject.length());
            subject = subject.substring(0, subjectScope.start());
        }
        var topicTerms = terms(normalize(topic));
        var schedule = new HashMap<Set<String>, Set<String>>();
        var next = NEXT_DATE.matcher(statement);
        while (next.find(end)) {
            String qualifier = statement.substring(end, next.start()).strip();
            if (!qualifier.isEmpty() && scope(qualifier).isEmpty() && !CONDITION.matcher(qualifier).lookingAt()) {
                break;
            }
            addAssignment(schedule, topicTerms, defaultScope, statement.substring(start, end), qualifier);
            start = next.start("value");
            end = next.end("value");
        }
        addAssignment(schedule, topicTerms, defaultScope, statement.substring(start, end), statement.substring(end));
        if (schedule.isEmpty()) {
            return;
        }

        Set<String> event = terms(normalize(subject));
        event.removeAll(FILLER);
        event.remove("date");
        var slot = new DateSlot(event, Set.copyOf(schedule.keySet()));
        var superseded = correction ? previous.get(slot) : null;
        var assertion = new Assertion(quote, Map.copyOf(schedule), correction,
                superseded == null ? null : superseded.text());
        previous.put(slot, assertion);
        result.add(assertion);
    }

    private void addAssignment(Map<Set<String>, Set<String>> schedule, Set<String> topic,
            Set<String> defaultScope, String date, String qualifier) {
        Set<String> scope = scope(qualifier.strip());
        if (scope.isEmpty()) {
            scope = defaultScope;
        }
        var applicable = new HashSet<>(topic);
        applicable.addAll(scope);
        if (applicable.containsAll(topics)) {
            schedule.computeIfAbsent(scope, ignored -> new HashSet<>()).add(normalizedDate(date));
        }
    }

    private static Set<String> scope(String qualifier) {
        var match = SCOPE.matcher(qualifier);
        if (!match.matches()) {
            return Set.of();
        }
        var words = terms(normalize(match.group("scope")));
        words.removeAll(FILLER);
        return Set.copyOf(words);
    }

    private static String normalizedDate(String value) {
        String[] fields = normalize(value).split("[/.,\\h-]+");
        boolean monthFirst = Character.isLetter(fields[0].charAt(0));
        if (monthFirst || Character.isLetter(fields[1].charAt(0))) {
            String month = fields[monthFirst ? 0 : 1];
            String day = fields[monthFirst ? 1 : 0];
            String year = fields.length == 3 ? fields[2] : "";
            return year + "/" + (MONTHS.indexOf(month.substring(0, 3)) + 1) + "/"
                    + Integer.parseInt(day.replaceFirst("[a-z]+$", ""));
        }
        int year = fields[0].length() == 4 ? 0 : 2;
        return fields[year] + "/" + Integer.parseInt(fields[year == 0 ? 1 : 0])
                + "/" + Integer.parseInt(fields[year == 0 ? 2 : 1]);
    }

    private boolean isTopicClause(String anchor) {
        return !CLAUSE_JOIN.matcher(anchor).find() && terms(normalize(anchor)).containsAll(topics);
    }

    private record DateSlot(Set<String> event, Set<Set<String>> scopes) {}

    record Assertion(String text, Map<Set<String>, Set<String>> dates, boolean correction, String replaces) {}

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
