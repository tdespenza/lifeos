package com.lifeos.assistant.finance;

import com.lifeos.assistant.audit.AssistantAuditDecision;
import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextState;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.stereotype.Service;

/** Returns bounded Finance aggregates without exposing raw postings or requiring a model. */
@Service
public class AssistantFinancialInsightService {

    private static final int MAX_RANGE_DAYS = 366;

    private final AssistantFinanceClient financeClient;
    private final AssistantAuditService auditService;

    public AssistantFinancialInsightService(
            AssistantFinanceClient financeClient, AssistantAuditService auditService) {
        this.financeClient = financeClient;
        this.auditService = auditService;
    }

    public FinancialInsight insight(
            AssistantSubject subject, LocalDate from, LocalDate to, String currency) {
        var decision = new AssistantAuditDecision(auditService, AssistantAuditRequestKind.GENERATION_REQUEST,
                Template.FINANCE, subject.accountId(), null);
        decision.context(ContextState.NOT_REACHED);
        return decision.run(() -> {
            if (from == null || to == null || currency == null || currency.isBlank()
                    || from.isAfter(to) || ChronoUnit.DAYS.between(from, to) > MAX_RANGE_DAYS) {
                decision.failure(AssistantAuditOutcome.INVALID_REQUEST);
                throw new AssistantFinanceUnavailableException();
            }
            decision.context(ContextState.UNAVAILABLE);
            AssistantFinanceClient.FinancialInsightSnapshot snapshot = financeClient.insights(
                    subject, from, to, currency);
            if (snapshot == null || snapshot.categories() == null || snapshot.limitations() == null) {
                throw new AssistantFinanceUnavailableException();
            }
            decision.context(ContextState.AGGREGATE);
            decision.localResult("deterministic-finance-aggregate", "bounded-minor-unit-aggregate-v1",
                    Output.FINANCE_INSIGHTS, 0);
            return new FinancialInsight(
                    snapshot.currency(), snapshot.from(), snapshot.to(), snapshot.incomeMinor(),
                    snapshot.expenseMinor(), snapshot.netMinor(), snapshot.categories(),
                    snapshot.truncated(), snapshot.limitations());
        });
    }

    public record FinancialInsight(
            String currency,
            LocalDate from,
            LocalDate to,
            long incomeMinor,
            long expenseMinor,
            long netMinor,
            List<AssistantFinanceClient.Category> categories,
            boolean truncated,
            List<String> limitations) {
    }
}
