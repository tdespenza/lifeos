package com.lifeos.assistant.journal;

import com.lifeos.assistant.audit.AssistantAuditDecision;
import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextId;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextState;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Produces a bounded deterministic journal digest until a reviewed provider is enabled. */
@Service
public class AssistantJournalSummaryService {

    private static final int DEFAULT_ENTRIES = 5;
    private static final int MAX_ENTRIES = 10;
    private static final int DEFAULT_CHARACTERS = 4_000;
    private static final int MAX_CHARACTERS = 16_384;

    private final AssistantJournalClient journalClient;
    private final AssistantAuditService auditService;

    public AssistantJournalSummaryService(AssistantJournalClient journalClient, AssistantAuditService auditService) {
        this.journalClient = journalClient;
        this.auditService = auditService;
    }

    public JournalSummary summarize(AssistantSubject subject, Integer requestedEntries, Integer requestedCharacters) {
        var decision = new AssistantAuditDecision(auditService, AssistantAuditRequestKind.GENERATION_REQUEST,
                Template.JOURNAL, subject.accountId(), null);
        decision.context(ContextState.NOT_REACHED);
        return decision.run(() -> {
            int maxEntries = requestedEntries == null ? DEFAULT_ENTRIES : requestedEntries;
            int maxCharacters = requestedCharacters == null ? DEFAULT_CHARACTERS : requestedCharacters;
            if (maxEntries < 1 || maxEntries > MAX_ENTRIES || maxCharacters < 256 || maxCharacters > MAX_CHARACTERS) {
                decision.failure(AssistantAuditOutcome.INVALID_REQUEST);
                throw new AssistantJournalUnavailableException();
            }
            decision.context(ContextState.UNAVAILABLE);
            AssistantJournalClient.JournalSnapshot snapshot = journalClient.journals(subject, maxEntries, maxCharacters);
            if (snapshot == null || snapshot.entries() == null || snapshot.limitations() == null
                    || snapshot.entries().size() > maxEntries) {
                throw new AssistantJournalUnavailableException();
            }
            List<UUID> ids = snapshot.entries().stream().map(AssistantJournalClient.JournalEntry::id).toList();
            decision.context(ids.stream().map(id -> new ContextId(id, null)).toList());
            String content = snapshot.entries().stream()
                    .map(entry -> entry.title() + ": " + firstSentence(entry.content()))
                    .filter(value -> !value.isBlank())
                    .collect(Collectors.joining("\n"));
            if (content.isEmpty()) {
                content = "No journal entries were available in the requested scope.";
            }
            if (content.length() > maxCharacters) {
                content = content.substring(0, maxCharacters);
            }
            decision.localResult("deterministic-journal-digest", "bounded-journal-summary-v1",
                    Output.JOURNAL_SUMMARY, content.length());
            return new JournalSummary(content, ids, snapshot.truncated(), snapshot.limitations());
        });
    }

    private static String firstSentence(String content) {
        int newline = content.indexOf('\n');
        int period = content.indexOf('.');
        int end = newline >= 0 && period >= 0 ? Math.min(newline, period + 1) : Math.max(newline, period >= 0 ? period + 1 : content.length());
        return content.substring(0, Math.min(end, 512)).trim();
    }

    public record JournalSummary(String content, List<UUID> sourceJournalIds, boolean truncated, List<String> limitations) {
    }
}
