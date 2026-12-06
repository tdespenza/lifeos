package com.lifeos.assistant.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.lifeos.assistant.audit.AssistantAuditDecision;
import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantAuditRecord.ContextId;
import com.lifeos.assistant.audit.AssistantAuditRecord.Template;
import com.lifeos.assistant.audit.AssistantAuditRequestKind;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.recommendation.AssistantRecommendationService;
import com.lifeos.assistant.tool.AssistantTaskGoalClient;
import com.lifeos.assistant.tool.AssistantTaskGoalClient.PlanningFact;
import com.lifeos.assistant.tool.AssistantTaskGoalClient.PlanningSnapshot;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Exercises the production Flyway DDL and the audit writer on PostgreSQL. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
    "spring.jpa.hibernate.ddl-auto=validate",
    "spring.flyway.enabled=true",
    "spring.flyway.locations=classpath:db/migration",
    "ai-assistant.audit-hmac-secret=assistant-postgres-audit-test-secret",
    "identity.workload-token=assistant-postgres-audit-test-workload-token"
})
class AssistantPostgresAuditMigrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("lifeos_ai_assistant")
            .withUsername("lifeos")
            .withPassword("assistant-test-postgres-password");

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired private AssistantAuditService auditService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AssistantRecommendationService recommendations;
    @MockitoBean private AssistantTaskGoalClient taskGoalClient;

    @Test
    void v6StoresAllEightDocumentAndChunkPairs() {
        UUID owner = UUID.randomUUID();
        UUID document = UUID.randomUUID();
        var chunks = IntStream.range(0, 8)
                .mapToObj(index -> new ContextId(document, new UUID(0L, index)))
                .toList();
        var decision = new AssistantAuditDecision(auditService, AssistantAuditRequestKind.GENERATION_REQUEST,
                Template.GROUNDED_ANSWER, owner, null);
        decision.context(chunks);
        decision.append(AssistantAuditOutcome.ALLOWED);

        String stored = jdbc.queryForObject("""
                SELECT retrieved_context_ids FROM assistant_request_audit_event WHERE owner_account_id = ?
                """, String.class, owner);
        assertThat(stored.split(",")).hasSize(8).containsExactlyElementsOf(chunks.stream()
                .map(chunk -> chunk.sourceId() + "/" + chunk.chunkId())
                .toList());
    }

    @Test
    void v6StoresAllEightReturnedRecommendationIds() {
        var subject = new AssistantSubject(UUID.randomUUID(), UUID.randomUUID(), "password", "a".repeat(64));
        var facts = IntStream.range(0, 8)
                .mapToObj(index -> new PlanningFact("TASK", new UUID(0L, index), "Synthetic task", "ACTIVE", 2, null))
                .toList();
        when(taskGoalClient.planningSnapshot(subject, 8)).thenReturn(new PlanningSnapshot(facts));

        var returnedIds = recommendations.recommend(subject, 8).stream()
                .map(AssistantRecommendationService.Recommendation::resourceId)
                .map(UUID::toString).toList();
        assertThat(returnedIds).containsExactlyElementsOf(facts.stream().map(fact -> fact.resourceId().toString()).toList());

        String stored = jdbc.queryForObject("""
                SELECT returned_context_ids FROM assistant_request_audit_event WHERE owner_account_id = ?
                """, String.class, subject.accountId());
        assertThat(stored.split(",")).hasSize(8).containsExactlyElementsOf(returnedIds);
    }
}
