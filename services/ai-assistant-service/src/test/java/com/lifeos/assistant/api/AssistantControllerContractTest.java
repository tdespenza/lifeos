package com.lifeos.assistant.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lifeos.assistant.analytics.AssistantAnalyticsClient;
import com.lifeos.assistant.audit.AiAuditHashEventFactory;
import com.lifeos.assistant.audit.AssistantAuditOutcome;
import com.lifeos.assistant.audit.AssistantRequestAuditEvent;
import com.lifeos.assistant.audit.AssistantRequestAuditEventRepository;
import com.lifeos.assistant.authorization.AssistantAccessService;
import com.lifeos.assistant.authorization.AssistantAuthenticationFailure;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.conversation.AssistantConversationRepository;
import com.lifeos.assistant.finance.AssistantFinanceClient;
import com.lifeos.assistant.history.AssistantConversationHistoryStore;
import com.lifeos.assistant.history.ConversationHistoryUnavailableException;
import com.lifeos.assistant.journal.AssistantJournalClient;
import com.lifeos.assistant.provider.AssistantGenerationService;
import com.lifeos.assistant.provider.AssistantProviderResponse;
import com.lifeos.assistant.provider.AssistantProviderTimeoutException;
import com.lifeos.assistant.retrieval.QdrantVectorStore;
import com.lifeos.assistant.tool.AssistantTaskGoalClient;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Executable HTTP contract for owner scope, safety, and the disabled-provider response. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:assistant-service-contract;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa",
    "spring.datasource.password=assistant-contract-password",
    "spring.jpa.hibernate.ddl-auto=validate",
    "spring.flyway.enabled=true",
    "spring.flyway.locations=classpath:db/migration-h2",
    "ai-assistant.audit-hmac-secret=assistant-contract-audit-secret",
    "identity.workload-token=assistant-contract-workload-token"
})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class AssistantControllerContractTest {

    private static final String BEARER = "Bearer assistant-contract-token";
    private static final String ACCESS_TOKEN_PROOF =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AssistantConversationRepository conversationRepository;

    @Autowired
    private AssistantRequestAuditEventRepository auditRepository;

    @MockitoBean
    private AssistantAccessService accessService;

    @MockitoBean
    private AssistantTaskGoalClient taskGoalClient;

    @MockitoBean
    private AssistantFinanceClient financeClient;

    @MockitoBean
    private AssistantJournalClient journalClient;

    @MockitoBean
    private AssistantAnalyticsClient analyticsClient;

    @MockitoBean
    private QdrantVectorStore vectorStore;

    @MockitoSpyBean
    private AssistantGenerationService generationService;

    @MockitoSpyBean
    private AssistantConversationHistoryStore historyStore;

    @MockitoSpyBean
    private AiAuditHashEventFactory eventFactory;

    @Autowired
    private JdbcTemplate jdbc;

    private AssistantSubject subject;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM ai_audit_hash_outbox_event");
        auditRepository.deleteAll();
        conversationRepository.deleteAll();
        subject = subject();
        when(accessService.authenticate(anyString())).thenReturn(subject);
    }

    @Test
    void createsOwnerScopedMetadataWithoutRetainingPromptOrOutput() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/assistant/conversations")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"purpose\":\"GOAL_PLANNING\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", org.hamcrest.Matchers.startsWith("/api/v1/assistant/conversations/")))
                .andExpect(header().string("ETag", "\"0\""))
                .andExpect(jsonPath("$.purpose").value("GOAL_PLANNING"))
                .andExpect(jsonPath("$.retainsPromptOrOutput").value(false))
                .andReturn();

        UUID conversationId = UUID.fromString(objectMapper.readTree(result.getResponse().getContentAsString()).path("id").asText());
        mockMvc.perform(get("/api/v1/assistant/conversations/{conversationId}", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(conversationId.toString()))
                .andExpect(jsonPath("$.retainsPromptOrOutput").value(false));
    }

    @Test
    void crossOwnerAndMissingConversationReturnTheSameNoDisclosureResponse() throws Exception {
        UUID conversationId = createConversation();
        when(accessService.authenticate(anyString())).thenReturn(otherSubject());

        MvcResult crossOwner = mockMvc.perform(get("/api/v1/assistant/conversations/{conversationId}", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isNotFound())
                .andReturn();
        MvcResult missing = mockMvc.perform(get("/api/v1/assistant/conversations/{conversationId}", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isNotFound())
                .andReturn();

        JsonNode crossOwnerBody = objectMapper.readTree(crossOwner.getResponse().getContentAsString());
        JsonNode missingBody = objectMapper.readTree(missing.getResponse().getContentAsString());
        assertThat(crossOwnerBody.path("code").asText()).isEqualTo(missingBody.path("code").asText());
        assertThat(crossOwnerBody.path("message").asText()).isEqualTo(missingBody.path("message").asText());
        assertThat(crossOwnerBody.path("retryable").asBoolean()).isEqualTo(missingBody.path("retryable").asBoolean());
        assertThat(crossOwner.getResponse().getContentAsString()).doesNotContain(conversationId.toString());
    }

    @Test
    void disabledProviderFailsClosedWithAStableNonContentError() throws Exception {
        UUID conversationId = createConversation();
        String prompt = "Please plan around alex@example.test";

        MvcResult result = mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/requests", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"" + prompt + "\",\"maxOutputTokens\":32,\"toolOperation\":\"DRAFT_TASK\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_PROVIDER_NOT_CONFIGURED"))
                .andExpect(jsonPath("$.retryable").value(false))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(prompt, "alex@example.test");
        assertThat(decision(result)).containsEntry("PROMPT_TEMPLATE_ID", "assistant-general-v1")
                .containsEntry("PROVIDER_ID", "disabled")
                .containsEntry("SAFETY_FLAGS", "PII_REDACTED")
                .containsEntry("REQUESTED_OUTPUT_TOKENS", 32)
                .containsEntry("OUTCOME", "PROVIDER_NOT_CONFIGURED");
    }

    @Test
    void groundedQuestionFailsClosedWhenVectorSearchIsNotProvisioned() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/assistant/grounded-questions")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"What does my document say?\",\"maxSources\":4}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("GROUNDED_ANSWER_UNAVAILABLE"))
                .andExpect(jsonPath("$.retryable").value(true))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("What does my document say?");
    }

    @Test
    void documentSummaryFailsClosedWithoutIndexedSourceOrProvider() throws Exception {
        mockMvc.perform(post("/api/v1/assistant/documents/{documentId}/summary", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("GROUNDED_ANSWER_UNAVAILABLE"));
    }

    @Test
    void historyReadFailsClosedWhenEncryptedMongoRetentionIsDisabled() throws Exception {
        UUID conversationId = createConversation();

        mockMvc.perform(get("/api/v1/assistant/conversations/{conversationId}/history", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ASSISTANT_HISTORY_UNAVAILABLE"))
                .andExpect(jsonPath("$.retryable").value(true));
    }

    @Test
    void conversationSummaryFailsClosedWhenEncryptedMongoRetentionIsDisabled() throws Exception {
        UUID conversationId = createConversation();

        mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/summary", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ASSISTANT_HISTORY_UNAVAILABLE"));
    }

    @Test
    void rejectsUnknownToolOperationsRatherThanDispatchingAnythingArbitrary() throws Exception {
        UUID conversationId = createConversation();

        mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/requests", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Help me plan\",\"toolOperation\":\"RUN_SHELL\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("TOOL_OPERATION_NOT_ALLOWED"));
    }

    @Test
    void requiresExplicitConfirmationBeforeExecutingTaskTool() throws Exception {
        UUID conversationId = createConversation();

        mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/tool-executions", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .header("Idempotency-Key", "assistant-task-confirmation-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operation\":\"DRAFT_TASK\",\"title\":\"Call dentist\",\"confirmed\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOOL_CONFIRMATION_REQUIRED"));

        verify(taskGoalClient, never()).createTask(any(), anyString(), any(), any(), anyString());
    }

    @Test
    void executesConfirmedTaskThroughTheBoundedTaskGoalAdapter() throws Exception {
        UUID conversationId = createConversation();
        UUID taskId = UUID.randomUUID();
        java.time.Instant createdAt = java.time.Instant.parse("2026-08-18T12:00:00Z");
        when(taskGoalClient.createTask(any(), anyString(), any(), any(), anyString()))
                .thenReturn(new AssistantTaskGoalClient.TaskCreationResult(
                        taskId, "Call dentist", "ACTIVE", 0, createdAt, createdAt, null, null, 3, null));

        mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/tool-executions", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .header("Idempotency-Key", "assistant-task-confirmation-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operation\":\"DRAFT_TASK\",\"title\":\"Call dentist\",\"confirmed\":true}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/tasks/" + taskId))
                .andExpect(jsonPath("$.taskId").value(taskId.toString()))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        verify(taskGoalClient).createTask(
                org.mockito.ArgumentMatchers.eq(subject),
                org.mockito.ArgumentMatchers.eq("Call dentist"),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("assistant-task-confirmation-2"));
    }

    @Test
    void executesConfirmedGoalThroughTheBoundedTaskGoalAdapter() throws Exception {
        UUID conversationId = createConversation();
        UUID goalId = UUID.randomUUID();
        java.time.Instant createdAt = java.time.Instant.parse("2026-08-18T12:00:00Z");
        when(taskGoalClient.createGoal(any(), anyString(), any(), any(), anyString()))
                .thenReturn(new AssistantTaskGoalClient.TaskCreationResult(
                        goalId, "Finish roadmap", "ACTIVE", 0, createdAt, createdAt, null, null, 1, null));

        mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/tool-executions", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .header("Idempotency-Key", "assistant-goal-confirmation-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operation\":\"DRAFT_GOAL\",\"title\":\"Finish roadmap\",\"confirmed\":true}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/goals/" + goalId))
                .andExpect(jsonPath("$.taskId").value(goalId.toString()))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        verify(taskGoalClient).createGoal(
                org.mockito.ArgumentMatchers.eq(subject),
                org.mockito.ArgumentMatchers.eq("Finish roadmap"),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("assistant-goal-confirmation-1"));
    }

    @Test
    void rejectsConfirmedToolKeyReuseWithDifferentPayload() throws Exception {
        UUID conversationId = createConversation();
        UUID taskId = UUID.randomUUID();
        java.time.Instant createdAt = java.time.Instant.parse("2026-08-18T12:00:00Z");
        when(taskGoalClient.createTask(any(), anyString(), any(), any(), anyString()))
                .thenReturn(new AssistantTaskGoalClient.TaskCreationResult(
                        taskId, "Call dentist", "ACTIVE", 0, createdAt, createdAt, null, null, 3, null));

        mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/tool-executions", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .header("Idempotency-Key", "assistant-confirmation-conflict-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operation\":\"DRAFT_TASK\",\"title\":\"Call dentist\",\"confirmed\":true}"))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/tool-executions", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .header("Idempotency-Key", "assistant-confirmation-conflict-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operation\":\"DRAFT_GOAL\",\"title\":\"Book vacation\",\"confirmed\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOOL_CONFIRMATION_CONFLICT"));

        verify(taskGoalClient).createTask(any(), anyString(), any(), any(), anyString());
        verify(taskGoalClient, never()).createGoal(any(), anyString(), any(), any(), anyString());
    }

    @Test
    void returnsOwnerScopedGoalPlanningRecommendations() throws Exception {
        UUID taskId = UUID.randomUUID();
        when(taskGoalClient.planningSnapshot(subject, 8))
                .thenReturn(new AssistantTaskGoalClient.PlanningSnapshot(List.of(
                        new AssistantTaskGoalClient.PlanningFact("TASK", taskId, "Call dentist", "ACTIVE", 1,
                                Instant.parse("2026-08-19T15:00:00Z")))));

        MvcResult result = mockMvc.perform(post("/api/v1/assistant/recommendations")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"maxResults\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.source").value("TASK_GOAL"))
                .andExpect(jsonPath("$.recommendations[0].resourceId").value(taskId.toString()))
                .andExpect(jsonPath("$.recommendations[0].title").value("Call dentist")).andReturn();
        assertThat(decision(result)).containsEntry("RETRIEVED_CONTEXT_IDS", taskId.toString())
                .containsEntry("OUTPUT_SUMMARY", "GOAL_RECOMMENDATIONS");
    }

    @Test
    void returnsAggregateFinancialInsightsWithoutRawTransactions() throws Exception {
        when(financeClient.insights(
                org.mockito.ArgumentMatchers.eq(subject),
                org.mockito.ArgumentMatchers.eq(java.time.LocalDate.parse("2026-08-01")),
                org.mockito.ArgumentMatchers.eq(java.time.LocalDate.parse("2026-08-18")),
                org.mockito.ArgumentMatchers.eq("USD")))
                .thenReturn(new AssistantFinanceClient.FinancialInsightSnapshot(
                        "USD",
                        java.time.LocalDate.parse("2026-08-01"),
                        java.time.LocalDate.parse("2026-08-18"),
                        10000,
                        4000,
                        6000,
                        List.of(new AssistantFinanceClient.Category("food", 0, 4000, -4000)),
                        false,
                        List.of("NO_FX_CONVERSION")));

        MvcResult result = mockMvc.perform(post("/api/v1/assistant/financial-insights")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"USD\",\"from\":\"2026-08-01\",\"to\":\"2026-08-18\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("FINANCE"))
                .andExpect(jsonPath("$.netMinor").value(6000))
                .andExpect(jsonPath("$.categories[0].category").value("food")).andReturn();
        assertThat(decision(result)).containsEntry("RETRIEVED_CONTEXT_IDS", "AGGREGATE")
                .containsEntry("OUTPUT_SUMMARY", "FINANCE_INSIGHTS");
    }

    @Test
    void returnsDeterministicJournalSummaryWithSourceIds() throws Exception {
        UUID journalId = UUID.randomUUID();
        when(journalClient.journals(subject, 5, 4000))
                .thenReturn(new AssistantJournalClient.JournalSnapshot(List.of(
                        new AssistantJournalClient.JournalEntry(
                                journalId, "Renewal", "date is Friday.", Instant.EPOCH, Instant.EPOCH, false)),
                        false, List.of()));

        MvcResult result = mockMvc.perform(post("/api/v1/assistant/journal-summary")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("PROFILE_JOURNAL"))
                .andExpect(jsonPath("$.sourceJournalIds[0]").value(journalId.toString()))
                .andExpect(jsonPath("$.content").value("Renewal: date is Friday.")).andReturn();
        assertThat(decision(result)).containsEntry("RETRIEVED_CONTEXT_IDS", journalId.toString())
                .containsEntry("OUTPUT_SUMMARY", "JOURNAL_SUMMARY");
    }

    @Test
    void returnsAnalyticsRecommendationsWithoutMutation() throws Exception {
        grantConsent("ANALYTICS");
        when(analyticsClient.insights(subject, 30)).thenReturn(new AssistantAnalyticsClient.AnalyticsSnapshot(
                List.of(new AssistantAnalyticsClient.Insight("focus-time", 42, List.of("focus.minutes"), "test")),
                false, List.of()));

        MvcResult result = mockMvc.perform(post("/api/v1/assistant/analytics-recommendations")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("ANALYTICS"))
                .andExpect(jsonPath("$.recommendations[0].key").value("focus-time"))
                .andExpect(jsonPath("$.recommendations[0].score").value(42))
                .andExpect(jsonPath("$.recommendations[0].periodDays").value(30)).andReturn();
        assertThat(decision(result)).containsEntry("RETRIEVED_CONTEXT_IDS", "AGGREGATE")
                .containsEntry("OUTPUT_SUMMARY", "ANALYTICS_RECOMMENDATIONS");
    }

    @Test
    void returnsConfirmedFinancialNoteAsNonMutatingProposal() throws Exception {
        UUID conversationId = createConversation();

        mockMvc.perform(post("/api/v1/assistant/conversations/{conversationId}/tool-executions", conversationId)
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .header("Idempotency-Key", "financial-note-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operation\":\"DRAFT_FINANCIAL_NOTE\",\"title\":\"Review dining spend\","
                                + "\"confirmed\":true}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.taskId").doesNotExist())
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andExpect(jsonPath("$.title").value("Review dining spend"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    }

    @Test
    void absentBearerFailsClosedBeforeConversationWork() throws Exception {
        doThrow(new AssistantAuthenticationFailure()).when(accessService).authenticate(isNull());

        mockMvc.perform(post("/api/v1/assistant/conversations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"purpose\":\"GENERAL\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }

    @Test
    void oversizedInboundRequestsPreserveCorrelationAndUseTheStableErrorEnvelope() throws Exception {
        String correlationId = UUID.randomUUID().toString();
        String oversizedBody = "{\"purpose\":\"" + "x".repeat(16_384) + "\"}";

        mockMvc.perform(post("/api/v1/assistant/conversations")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .header("X-Correlation-ID", correlationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversizedBody))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Correlation-ID", correlationId))
                .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"))
                .andExpect(jsonPath("$.message").value("Request payload too large"))
                .andExpect(jsonPath("$.retryable").value(false))
                .andExpect(jsonPath("$.correlationId").value(correlationId));
    }

    @Test
    void auditsMalformedAndUnauthenticatedCommandsWithoutAnOwnerOrPrivateValues() throws Exception {
        MvcResult malformed = mockMvc.perform(post("/api/v1/assistant/grounded-questions")
                        .header("X-Correlation-ID", "Bearer private-header")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"private-question\",\"maxSources\":99}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(decision(malformed, null)).containsEntry("REQUEST_KIND", "REQUEST_VALIDATION")
                .containsEntry("OUTCOME", "INVALID_REQUEST");
        assertThat(correlation(malformed)).matches("[0-9a-f-]{36}");

        doThrow(new AssistantAuthenticationFailure()).when(accessService).authenticate(isNull());
        MvcResult unauthenticated = mockMvc.perform(post("/api/v1/assistant/grounded-questions")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"private-question\"}"))
                .andExpect(status().isUnauthorized()).andReturn();
        assertThat(decision(unauthenticated, null)).containsEntry("REQUEST_KIND", "AUTHENTICATION")
                .containsEntry("OUTCOME", "AUTHENTICATION_FAILED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void groundedDecisionsUseSelectedChunksAndActualProviderMetadata(boolean summary) throws Exception {
        grantConsent("DOCUMENTS");
        UUID document = UUID.randomUUID();
        UUID latest = UUID.randomUUID();
        UUID stale = UUID.randomUUID();
        var evidence = new QdrantVectorStore.RetrievedChunk(document, latest, "private-evidence", 1.0, 2L);
        if (summary) {
            when(vectorStore.fetchDocument(subject.accountId(), document)).thenReturn(new QdrantVectorStore.SearchResult(true,
                    List.of(new QdrantVectorStore.RetrievedChunk(document, stale, "private-stale", 1.0, 1L), evidence)));
        } else {
            when(vectorStore.search(subject.accountId(), "What happened?", 8))
                    .thenReturn(new QdrantVectorStore.SearchResult(true, List.of(evidence)));
        }
        doReturn(new AssistantProviderResponse("private-answer", "actual-provider", "actual-model", new BigDecimal("0.82")))
                .when(generationService).generate(any());
        var path = summary ? "/api/v1/assistant/documents/" + document + "/summary" : "/api/v1/assistant/grounded-questions";
        var body = summary ? "{\"maxOutputTokens\":64}" : "{\"query\":\"What happened?\",\"maxOutputTokens\":64}";
        MvcResult response = mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn();

        assertThat(decision(response))
                .containsEntry("PROMPT_TEMPLATE_ID", summary ? "assistant-document-summary-v1" : "assistant-grounded-document-answer-v1")
                .containsEntry("RETRIEVED_CONTEXT_IDS", document + "/" + latest)
                .containsEntry("PROVIDER_ID", "actual-provider")
                .containsEntry("MODEL_NAME", "actual-model")
                .containsEntry("CONFIDENCE_SCORE", new BigDecimal("0.8200"))
                .containsEntry("REQUESTED_OUTPUT_TOKENS", 64)
                .containsEntry("OUTCOME", "ALLOWED")
                .containsEntry("OUTPUT_SUMMARY", summary ? "DOCUMENT_SUMMARY" : "GROUNDED_ANSWER");
        assertThat(allAuditFacts(response).toString()).doesNotContain("private-evidence", "private-answer", "What happened?");
    }

    @Test
    void summaryProviderTimeoutRetainsItsOwnTemplateAndAttemptedMetadata() throws Exception {
        UUID conversation = createConversation();
        doReturn(List.of(new AssistantConversationHistoryStore.HistoryEntry("user", "private-history", Instant.EPOCH)))
                .when(historyStore).read(subject.accountId(), conversation);
        doThrow(new AssistantProviderTimeoutException()).when(generationService).generate(any());

        MvcResult result = mockMvc.perform(post("/api/v1/assistant/conversations/{id}/summary", conversation)
                        .header(HttpHeaders.AUTHORIZATION, BEARER).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"maxOutputTokens\":31}"))
                .andExpect(status().isGatewayTimeout()).andReturn();

        assertThat(decision(result)).containsEntry("PROMPT_TEMPLATE_ID", "assistant-session-summary-v1")
                .containsEntry("REQUESTED_OUTPUT_TOKENS", 31)
                .containsEntry("PROVIDER_ID", "disabled")
                .containsEntry("OUTCOME", "PROVIDER_TIMEOUT")
                .containsEntry("OUTPUT_SUMMARY", "NOT_GENERATED");
        assertThat(allAuditFacts(result).toString()).doesNotContain("private-history");
    }

    @Test
    void successfulSessionSummaryCommitsTheProviderResult() throws Exception {
        UUID conversation = createConversation();
        doReturn(List.of(new AssistantConversationHistoryStore.HistoryEntry("user", "private-history", Instant.EPOCH)))
                .when(historyStore).read(subject.accountId(), conversation);
        doReturn(new AssistantProviderResponse("private-summary", "summary-provider", "summary-model", null))
                .when(generationService).generate(any());

        MvcResult result = mockMvc.perform(post("/api/v1/assistant/conversations/{id}/summary", conversation)
                        .header(HttpHeaders.AUTHORIZATION, BEARER).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").value("private-summary")).andReturn();
        assertThat(decision(result)).containsEntry("PROMPT_TEMPLATE_ID", "assistant-session-summary-v1")
                .containsEntry("OUTPUT_SUMMARY", "SESSION_SUMMARY")
                .containsEntry("PROVIDER_ID", "summary-provider")
                .containsEntry("RETRIEVED_CONTEXT_IDS", "AGGREGATE")
                .containsEntry("OUTCOME", "ALLOWED");
        assertThat(allAuditFacts(result).toString()).doesNotContain("private-history", "private-summary");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            recommendations | assistant-goal-planning-recommendations-v1 | {}
            financial-insights | assistant-finance-insights-v1 | {"from":"2026-08-01","to":"2026-08-18","currency":"USD"}
            journal-summary | assistant-journal-summary-v1 | {}
            analytics-recommendations | assistant-analytics-recommendations-v1 | {}
            """)
    void deterministicPathsAuditMissingDependencyResponses(String path, String template, String body) throws Exception {
        grantConsent("ANALYTICS");
        MvcResult result = mockMvc.perform(post("/api/v1/assistant/" + path).header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isServiceUnavailable()).andReturn();

        assertThat(decision(result)).containsEntry("PROMPT_TEMPLATE_ID", template)
                .containsEntry("OUTCOME", "DEPENDENCY_UNAVAILABLE")
                .containsEntry("RETRIEVED_CONTEXT_IDS", "UNAVAILABLE")
                .containsEntry("OUTPUT_SUMMARY", "NOT_GENERATED");
    }

    @Test
    void conversationHistoryFailureRecordsTheModelResponseWithoutClaimingSuccess() throws Exception {
        UUID conversation = createConversation();
        doReturn(new AssistantProviderResponse("private-content", "actual-provider", "actual-model", null))
                .when(generationService).generate(any());
        doThrow(new ConversationHistoryUnavailableException(new IllegalStateException("private-history-error")))
                .when(historyStore).append(subject.accountId(), conversation, "assistant", "private-content");

        MvcResult response = mockMvc.perform(post("/api/v1/assistant/conversations/{id}/requests", conversation)
                        .header(HttpHeaders.AUTHORIZATION, BEARER).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"private-question\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ASSISTANT_HISTORY_UNAVAILABLE")).andReturn();

        assertThat(decision(response)).containsEntry("OUTPUT_SUMMARY", "CONVERSATION_RESPONSE")
                .containsEntry("OUTCOME", "HISTORY_UNAVAILABLE")
                .containsEntry("PROVIDER_ID", "actual-provider");
        assertThat(response.getResponse().getContentAsString()).doesNotContain("private-content", "private-history-error");
    }

    @Test
    void unexpectedProviderFailureHasOneAuditWithoutExceptionContent(CapturedOutput logs) throws Exception {
        UUID conversation = createConversation();
        doThrow(new IllegalStateException("private-provider-error")).when(generationService).generate(any());
        MvcResult result = mockMvc.perform(post("/api/v1/assistant/conversations/{id}/requests", conversation)
                        .header(HttpHeaders.AUTHORIZATION, BEARER).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"private-question\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("ASSISTANT_INTERNAL_FAILURE")).andReturn();

        assertThat(decision(result)).containsEntry("OUTCOME", "INTERNAL_FAILURE");
        assertThat(allAuditFacts(result).toString()).doesNotContain("private-provider-error", "private-question");
        assertThat(logs.getAll()).doesNotContain("private-provider-error", "private-question");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void toolCommitFailureBlocksAndSameKeyRetryReconcilesWithoutAnotherMutation(
            boolean failAttempt, CapturedOutput logs) throws Exception {
        UUID conversation = createConversation();
        UUID task = UUID.randomUUID();
        String key = "private-confirmation";
        String title = "private-tool-title";
        var created = new AssistantTaskGoalClient.TaskCreationResult(
                task, title, "ACTIVE", 0, Instant.EPOCH, Instant.EPOCH, null, null, 3, null);
        var downstreamSnapshot = new AtomicReference<AssistantTaskGoalClient.TaskCreationResult>();
        when(taskGoalClient.createTask(any(), anyString(), any(), any(), anyString())).thenAnswer(invocation -> {
            assertThat(invocation.<String>getArgument(4)).isEqualTo(key);
            assertThat(investigate(com.lifeos.assistant.observability.RequestContext.CORRELATION_ID.get(), subject.accountId()))
                    .extracting(row -> row.get("TOOL_EXECUTION_STATE")).contains("ATTEMPTED");
            downstreamSnapshot.compareAndSet(null, created);
            return downstreamSnapshot.get();
        });
        var injectFailure = new AtomicBoolean(true);
        doAnswer(invocation -> {
            AssistantRequestAuditEvent event = invocation.getArgument(0);
            var outcome = failAttempt ? AssistantAuditOutcome.TOOL_ATTEMPTED : AssistantAuditOutcome.TOOL_EXECUTED;
            if (event.getOutcome() == outcome && injectFailure.getAndSet(false)) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        throw new IllegalStateException("private-database-error");
                    }
                });
            }
            return invocation.callRealMethod();
        }).when(eventFactory).createPayload(any());

        MvcResult blocked = mockMvc.perform(tool(conversation, key, title))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(failAttempt
                        ? "ASSISTANT_AUDIT_UNAVAILABLE" : "TOOL_AUDIT_INDETERMINATE"))
                .andReturn();
        assertThat(blocked.getResponse().getContentAsString())
                .contains(correlation(blocked)).doesNotContain(title, "private-database-error", key);
        assertThat(downstreamSnapshot.get()).isEqualTo(failAttempt ? null : created);
        var blockedRows = investigate(correlation(blocked), subject.accountId());
        if (failAttempt) {
            assertThat(blockedRows).isEmpty();
        } else {
            assertThat(blockedRows).extracting(row -> row.get("TOOL_EXECUTION_STATE")).containsExactly("ATTEMPTED");
        }
        assertThat(outboxCount(blocked)).isEqualTo(blockedRows.size());

        MvcResult recovered = mockMvc.perform(tool(conversation, key, title))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.taskId").value(task.toString())).andReturn();
        assertThat(downstreamSnapshot.get()).isSameAs(created);
        assertThat(investigate(correlation(recovered), subject.accountId()))
                .extracting(row -> row.get("TOOL_EXECUTION_STATE")).containsExactly("ATTEMPTED", "COMPLETED");
        assertThat(outboxCount(recovered)).isEqualTo(2);
        assertThat(logs.getAll()).contains("Assistant audit blocked correlationId=" + correlation(blocked))
                .doesNotContain(title, key, "private-database-error");
        String exported = jdbc.queryForList("SELECT payload_json FROM ai_audit_hash_outbox_event").toString();
        assertThat(exported).contains(correlation(recovered)).doesNotContain(title, key, "private-database-error");
        assertThat(allAuditFacts(recovered).toString()).doesNotContain(title, key);
    }

    @Test
    void unavailableConsentAndEmptyEvidenceAreDifferentDecisions() throws Exception {
        var request = post("/api/v1/assistant/grounded-questions")
                .header(HttpHeaders.AUTHORIZATION, BEARER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"What happened?\"}");
        grantConsent("JOURNALS");
        MvcResult denied = mockMvc.perform(request).andExpect(status().isForbidden()).andReturn();
        assertThat(decision(denied)).containsEntry("OUTCOME", "ACCESS_DENIED")
                .containsEntry("RETRIEVED_CONTEXT_IDS", "NOT_REACHED")
                .containsEntry("SAFETY_FLAGS", "NOT_ASSESSED");

        grantConsent("DOCUMENTS");
        when(vectorStore.search(subject.accountId(), "What happened?", 8))
                .thenReturn(new QdrantVectorStore.SearchResult(true, List.of()));
        MvcResult empty = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
        assertThat(decision(empty)).containsEntry("OUTCOME", "INSUFFICIENT_EVIDENCE")
                .containsEntry("RETRIEVED_CONTEXT_IDS", "EMPTY");
    }

    @Test
    void toolTransportFailurePersistsAnIndeterminateOutcome() throws Exception {
        UUID conversation = createConversation();
        when(taskGoalClient.createTask(any(), anyString(), any(), any(), anyString()))
                .thenThrow(new com.lifeos.assistant.tool.AssistantTaskToolUnavailableException());
        MvcResult response = mockMvc.perform(tool(conversation, "transport-failure", "private-title"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("TOOL_UNAVAILABLE")).andReturn();
        assertThat(investigate(correlation(response), subject.accountId()))
                .extracting(row -> row.get("TOOL_EXECUTION_STATE")).containsExactly("ATTEMPTED", "INDETERMINATE");
    }

    private void grantConsent(String category) {
        when(journalClient.personalization(subject)).thenReturn(
                new AssistantJournalClient.PersonalizationSnapshot(true, true, List.of(category)));
    }

    private static MockHttpServletRequestBuilder tool(UUID conversation, String key, String title) {
        return post("/api/v1/assistant/conversations/{id}/tool-executions", conversation)
                .header(HttpHeaders.AUTHORIZATION, BEARER).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"operation\":\"DRAFT_TASK\",\"title\":\"" + title + "\",\"confirmed\":true}");
    }

    private Map<String, Object> decision(MvcResult result) {
        return decision(result, subject.accountId());
    }

    private Map<String, Object> decision(MvcResult result, UUID owner) {
        var rows = investigate(correlation(result), owner);
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private List<Map<String, Object>> investigate(String correlationId, UUID owner) {
        String columns = """
                SELECT occurred_at, request_kind, outcome, prompt_template_id, requested_output_tokens,
                       retrieved_context_ids, provider_id, model_name, output_summary, confidence_score,
                       safety_flags, tool_operation, tool_execution_state, commitment_version
                FROM assistant_request_audit_event
                WHERE correlation_id = ?
                """;
        Timestamp since = Timestamp.from(Instant.now().minusSeconds(60));
        if (owner == null) {
            return jdbc.queryForList(columns + " AND owner_account_id IS NULL AND occurred_at >= ? ORDER BY occurred_at, id LIMIT 100",
                    correlationId, since);
        }
        return jdbc.queryForList(columns + " AND owner_account_id = ? AND occurred_at >= ? ORDER BY occurred_at, id LIMIT 100",
                correlationId, owner, since);
    }

    private List<Map<String, Object>> allAuditFacts(MvcResult response) {
        return jdbc.queryForList("SELECT * FROM assistant_request_audit_event WHERE correlation_id = ?", correlation(response));
    }

    private int outboxCount(MvcResult response) {
        return jdbc.queryForObject("SELECT count(*) FROM ai_audit_hash_outbox_event WHERE payload_json LIKE ?",
                Integer.class, "%" + correlation(response) + "%");
    }

    private static String correlation(MvcResult result) {
        return result.getResponse().getHeader("X-Correlation-ID");
    }

    private UUID createConversation() throws Exception {
        JsonNode body = objectMapper.readTree(mockMvc.perform(post("/api/v1/assistant/conversations")
                        .header(HttpHeaders.AUTHORIZATION, BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"purpose\":\"GENERAL\"}"))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString());
        return UUID.fromString(body.path("id").asText());
    }

    private static AssistantSubject subject() {
        return new AssistantSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ACCESS_TOKEN_PROOF);
    }

    private static AssistantSubject otherSubject() {
        return new AssistantSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ACCESS_TOKEN_PROOF);
    }
}
