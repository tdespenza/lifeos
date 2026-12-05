package com.lifeos.assistant.recommendation;

import com.lifeos.assistant.audit.AssistantAuditDecision;
import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextId;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextState;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.tool.AssistantTaskGoalClient;
import com.lifeos.assistant.tool.AssistantTaskToolDeniedException;
import com.lifeos.assistant.tool.AssistantTaskToolUnavailableException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Deterministic, owner-scoped goal/task recommendation ranking. */
@Service
public class AssistantRecommendationService {

    public static final int DEFAULT_MAX_RESULTS = 5;
    public static final int MAX_RESULTS = 8;

    private final AssistantTaskGoalClient taskGoalClient;
    private final AssistantAuditService auditService;

    public AssistantRecommendationService(
            AssistantTaskGoalClient taskGoalClient, AssistantAuditService auditService) {
        this.taskGoalClient = taskGoalClient;
        this.auditService = auditService;
    }

    public List<Recommendation> recommend(AssistantSubject subject, Integer requestedMaxResults) {
        var decision = new AssistantAuditDecision(auditService, AssistantAuditRequestKind.GENERATION_REQUEST,
                Template.RECOMMENDATIONS, subject.accountId(), null);
        decision.context(ContextState.NOT_REACHED);
        return decision.run(() -> {
            int maxResults = requestedMaxResults == null ? DEFAULT_MAX_RESULTS : requestedMaxResults;
            if (maxResults < 1 || maxResults > MAX_RESULTS) {
                decision.failure(AssistantAuditOutcome.INVALID_REQUEST);
                throw new AssistantRecommendationUnavailableException();
            }
            decision.context(ContextState.UNAVAILABLE);
            AssistantTaskGoalClient.PlanningSnapshot snapshot;
            try {
                snapshot = taskGoalClient.planningSnapshot(subject, MAX_RESULTS);
            } catch (AssistantTaskToolDeniedException exception) {
                throw new AssistantRecommendationDeniedException();
            } catch (AssistantTaskToolUnavailableException exception) {
                throw new AssistantRecommendationUnavailableException(exception);
            }
            if (snapshot == null || snapshot.facts() == null || snapshot.facts().size() > MAX_RESULTS) {
                throw new AssistantRecommendationUnavailableException();
            }
            Instant now = Instant.now();
            var candidates = snapshot.facts().stream()
                    .filter(fact -> fact != null && fact.resourceId() != null && fact.title() != null)
                    .toList();
            decision.context(candidates.stream().map(fact -> new ContextId(fact.resourceId(), null)).toList());
            List<Recommendation> recommendations = candidates.stream()
                    .sorted(priorityOrder(now))
                    .limit(maxResults)
                    .map(fact -> toRecommendation(fact, now))
                    .toList();
            decision.returnedContext(recommendations.stream().map(Recommendation::resourceId).toList());
            decision.localResult("deterministic-planner", "priority-deadline-ranker-v1",
                    recommendations.isEmpty() ? Output.NO_ACTIONABLE_ITEMS : Output.GOAL_RECOMMENDATIONS,
                    recommendations.stream().mapToInt(recommendation -> recommendation.title().length()).sum());
            return recommendations;
        });
    }

    private static Comparator<AssistantTaskGoalClient.PlanningFact> priorityOrder(Instant now) {
        return Comparator
                .comparing((AssistantTaskGoalClient.PlanningFact fact) -> isOverdue(fact.dueAt(), now))
                .reversed()
                .thenComparingInt(AssistantTaskGoalClient.PlanningFact::priority)
                .thenComparing(AssistantTaskGoalClient.PlanningFact::dueAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(AssistantTaskGoalClient.PlanningFact::resourceId);
    }

    private static boolean isOverdue(Instant dueAt, Instant now) {
        return dueAt != null && dueAt.isBefore(now);
    }

    private static Recommendation toRecommendation(
            AssistantTaskGoalClient.PlanningFact fact, Instant now) {
        String reason;
        if (isOverdue(fact.dueAt(), now)) {
            reason = "Overdue active " + fact.resourceType().toLowerCase();
        } else if (fact.dueAt() != null && !fact.dueAt().isAfter(now.plus(Duration.ofDays(2)))) {
            reason = "Due within two days";
        } else if (fact.priority() <= 1) {
            reason = "High priority active work";
        } else {
            reason = "Next active planning item";
        }
        return new Recommendation(
                fact.resourceType(), fact.resourceId(), fact.title(), reason, fact.priority(), fact.dueAt());
    }

    public record Recommendation(
            String resourceType,
            UUID resourceId,
            String title,
            String reason,
            int priority,
            Instant dueAt) {
    }
}
