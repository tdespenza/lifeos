package com.lifeos.assistant.audit;

import com.lifeos.assistant.audit.AssistantAuditRecord.ToolState;
import com.lifeos.assistant.config.AiAssistantProperties;
import com.lifeos.assistant.observability.RequestContext;
import com.lifeos.events.v1.EventContract;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Persists audit metadata and its eligible hash-only projection as one durable operation. */
@Service
public class AssistantAuditService {

    private static final Logger LOG = LoggerFactory.getLogger(AssistantAuditService.class);
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    // These literal labels are reviewed here. Configuration and adapter response strings
    // outside the lists are represented by a keyed reference even if they look like identifiers.
    private static final Set<String> PROVIDER_LABELS = Set.of(
            "disabled", "local-deterministic", "openai-compatible", "deterministic-planner",
            "deterministic-finance-aggregate", "deterministic-journal-digest", "deterministic-analytics-insights");
    private static final Set<String> MODEL_LABELS = Set.of(
            "unconfigured", "priority-deadline-ranker-v1", "bounded-minor-unit-aggregate-v1",
            "bounded-journal-summary-v1", "bounded-analytics-v1");

    private final AssistantRequestAuditEventRepository repository;
    private final AiAuditHashOutboxEventRepository outboxRepository;
    private final AiAuditHashEventFactory eventFactory;
    private final SecretKeySpec fingerprintKey;
    private final TransactionTemplate transaction;
    private final MeterRegistry meters;

    public AssistantAuditService(
            AssistantRequestAuditEventRepository repository,
            AiAuditHashOutboxEventRepository outboxRepository,
            AiAuditHashEventFactory eventFactory,
            AiAssistantProperties properties,
            PlatformTransactionManager transactionManager,
            MeterRegistry meters) {
        this.repository = repository;
        this.outboxRepository = outboxRepository;
        this.eventFactory = eventFactory;
        this.meters = meters;
        fingerprintKey = new SecretKeySpec(
                properties.getAuditHmacSecret().getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM);
        transaction = new TransactionTemplate(transactionManager);
        transaction.setTimeout(5);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Translation encloses both execution and commit, including transaction-start failures. */
    public void record(AssistantAuditRecord record) {
        UUID correlationId = record.correlationId();
        try {
            var auditEvent = new AssistantRequestAuditEvent(
                    record,
                    fingerprint(record.inputForFingerprintOnly()),
                    fingerprint(record.outputForFingerprintOnly()),
                    fingerprint(RequestContext.CLIENT_ADDRESS.orElse("unknown")),
                    identifierReference("provider", record.providerId(), PROVIDER_LABELS),
                    identifierReference("model", record.modelName(), MODEL_LABELS));
            transaction.executeWithoutResult(status -> {
                repository.save(auditEvent);
                if (auditEvent.getOwnerAccountId() != null && auditEvent.getConversationId() != null) {
                    outboxRepository.save(new AiAuditHashOutboxEvent(
                            auditEvent,
                            EventContract.AI_AUDIT_HASH_REQUESTED_V1_TYPE,
                            EventContract.AI_AUDIT_HASH_REQUESTED_V1_TOPIC,
                            eventFactory.createPayload(auditEvent),
                            auditEvent.getOccurredAt()));
                }
            });
        } catch (RuntimeException exception) {
            boolean toolIndeterminate = record.toolExecutionState() == ToolState.COMPLETED
                    || record.toolExecutionState() == ToolState.INDETERMINATE;
            String phase = toolIndeterminate ? "tool_indeterminate"
                    : record.outcome() == AssistantAuditOutcome.TOOL_ATTEMPTED ? "tool_attempt" : "terminal";
            meters.counter("assistant.audit.blocked", "phase", phase).increment();
            LOG.warn("Assistant audit blocked correlationId={} phase={} kind={}", correlationId, phase, record.requestKind());
            throw new AssistantAuditUnavailableException(toolIndeterminate);
        }
    }

    private String identifierReference(String field, String value, Set<String> labels) {
        if (value == null) {
            return "not-invoked";
        }
        return labels.contains(value) ? value : fingerprint("assistant-audit/" + field + ":" + value);
    }

    private String fingerprint(String value) {
        if (value == null) {
            return null;
        }
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(fingerprintKey);
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Audit fingerprinting unavailable", exception);
        }
    }
}
