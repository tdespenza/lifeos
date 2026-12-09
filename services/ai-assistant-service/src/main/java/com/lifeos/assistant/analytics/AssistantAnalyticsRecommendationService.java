package com.lifeos.assistant.analytics;

import com.lifeos.assistant.audit.AssistantAuditDecision;
import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextState;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.journal.AssistantJournalClient;
import com.lifeos.assistant.journal.AssistantJournalDeniedException;
import com.lifeos.assistant.journal.AssistantJournalUnavailableException;
import java.util.List;
import org.springframework.stereotype.Service;

/** Maps bounded Analytics insights into deterministic, non-mutating assistant recommendations. */
@Service
public class AssistantAnalyticsRecommendationService {
    private final AssistantAnalyticsClient client;
    private final AssistantJournalClient profileClient;
    private final AssistantAuditService auditService;

    public AssistantAnalyticsRecommendationService(
            AssistantAnalyticsClient client,
            AssistantJournalClient profileClient,
            AssistantAuditService auditService) {
        this.client = client;
        this.profileClient = profileClient;
        this.auditService = auditService;
    }

    public AnalyticsRecommendations recommend(AssistantSubject subject, Integer requestedPeriodDays) {
        var decision = new AssistantAuditDecision(auditService, AssistantAuditRequestKind.GENERATION_REQUEST,
                Template.ANALYTICS, subject.accountId(), null);
        decision.context(ContextState.NOT_REACHED);
        return decision.run(() -> {
            int periodDays = requestedPeriodDays == null ? 30 : requestedPeriodDays;
            if (periodDays < 1 || periodDays > 90) {
                decision.failure(AssistantAuditOutcome.INVALID_REQUEST);
                throw new AssistantAnalyticsUnavailableException();
            }
            requireConsent(subject);
            decision.context(ContextState.UNAVAILABLE);
            AssistantAnalyticsClient.AnalyticsSnapshot snapshot = client.insights(subject, periodDays);
            if (snapshot == null || snapshot.insights() == null || snapshot.limitations() == null) {
                throw new AssistantAnalyticsUnavailableException();
            }
            List<Recommendation> recommendations = snapshot.insights().stream()
                    .map(insight -> new Recommendation(
                            insight.key(), message(insight), insight.score(), insight.evidenceKeys(), periodDays))
                    .toList();
            decision.context(ContextState.AGGREGATE);
            decision.localResult("deterministic-analytics-insights", "bounded-analytics-v1",
                    Output.ANALYTICS_RECOMMENDATIONS, 0);
            return new AnalyticsRecommendations(recommendations, snapshot.truncated(), snapshot.limitations());
        });
    }

    private void requireConsent(AssistantSubject subject) {
        try {
            var consent = profileClient.personalization(subject);
            if (consent == null || consent.allowedContextCategories() == null) {
                throw new AssistantAnalyticsUnavailableException();
            }
            if (!consent.consentGranted()
                    || !consent.personalizationEnabled()
                    || !consent.allowedContextCategories().contains("ANALYTICS")) {
                throw new AssistantAnalyticsDeniedException();
            }
        } catch (AssistantJournalDeniedException exception) {
            throw new AssistantAnalyticsDeniedException();
        } catch (AssistantJournalUnavailableException exception) {
            throw new AssistantAnalyticsUnavailableException(exception);
        }
    }

    private static String message(AssistantAnalyticsClient.Insight insight) {
        return switch (insight.key()) {
            case "task-follow-through" -> "Keep your current task completion rhythm.";
            case "task-completion-opportunity" -> "Review open tasks and choose one small next action.";
            case "focus-time" -> "Protect another focused block based on your recent focus time.";
            default -> "Review this productivity signal before making a change.";
        };
    }

    public record AnalyticsRecommendations(List<Recommendation> recommendations, boolean truncated, List<String> limitations) {}
    public record Recommendation(String key, String message, int score, List<String> evidenceKeys, int periodDays) {
        public Recommendation(String key, String message, int score, List<String> evidenceKeys) {
            this(key, message, score, evidenceKeys, 30);
        }
    }
}
