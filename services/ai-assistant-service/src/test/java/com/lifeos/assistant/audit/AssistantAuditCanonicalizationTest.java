package com.lifeos.assistant.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lifeos.assistant.audit.AssistantAuditRecord.ContextId;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextState;
import com.lifeos.assistant.audit.AssistantAuditRecord.Output;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRecord.ToolState;
import com.lifeos.assistant.safety.AssistantSafetyFlag;
import com.lifeos.assistant.tool.AssistantToolOperation;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AssistantAuditCanonicalizationTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID CORRELATION = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final ContextId FIRST = new ContextId(OWNER, OWNER);
    private static final ContextId SECOND = new ContextId(OWNER, CORRELATION);
    private static final AssistantSafetyFlag REDACTED = AssistantSafetyFlag.PII_REDACTED;
    private static final AssistantSafetyFlag LIMITED = AssistantSafetyFlag.INPUT_TOKEN_LIMIT_EXCEEDED;

    @Test
    void commitmentUsesCanonicalSafeFieldsIndependentOfCollectionAndDecimalRepresentation() {
        var first = event(record(List.of(SECOND, FIRST, FIRST), new LinkedHashSet<>(List.of(REDACTED, LIMITED)),
                new BigDecimal("0.82"), "sk-private-model-value"));
        var reordered = event(record(List.of(FIRST, SECOND), new LinkedHashSet<>(List.of(LIMITED, REDACTED)),
                new BigDecimal("0.8200"), "Bearer private-model-value"));

        assertThat(first.getAuditHashSha256()).isEqualTo(reordered.getAuditHashSha256());
        assertThat(first).extracting("commitmentVersion", "retrievedContextIds", "safetyFlags", "providerId", "modelName",
                        "confidenceScore")
                .containsExactly(2, OWNER + "/" + OWNER + "," + OWNER + "/" + CORRELATION,
                        "INPUT_TOKEN_LIMIT_EXCEEDED,PII_REDACTED", "provider", "unavailable", new BigDecimal("0.8200"));
    }

    @Test
    void contextBoundRejectsOversizedAuditInputs() {
        assertThatThrownBy(() -> record(Collections.nCopies(33, FIRST), Set.of(), null, "model"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static AssistantAuditRecord record(
            List<ContextId> ids, Set<AssistantSafetyFlag> flags, BigDecimal confidence, String model) {
        return new AssistantAuditRecord(null, OWNER, AssistantAuditRequestKind.GENERATION_REQUEST,
                AssistantAuditOutcome.ALLOWED, Template.GROUNDED_ANSWER, null, 0, 0, 32,
                ContextState.PRESENT, ids, flags, "provider", model, Output.GROUNDED_ANSWER, null, 0, confidence,
                AssistantToolOperation.NONE, ToolState.NOT_REQUESTED, 12, CORRELATION);
    }

    private static AssistantRequestAuditEvent event(AssistantAuditRecord record) {
        return new AssistantRequestAuditEvent(record, null, null, "a".repeat(64));
    }
}
