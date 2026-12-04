package com.lifeos.assistant.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lifeos.assistant.authorization.AssistantAccessService;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.journal.AssistantJournalClient;
import com.lifeos.assistant.retrieval.AssistantVaultClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:assistant-summary-contract;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa",
    "spring.datasource.password=assistant-contract-password",
    "spring.jpa.hibernate.ddl-auto=validate",
    "spring.flyway.enabled=true",
    "spring.flyway.locations=classpath:db/migration-h2",
    "ai-assistant.audit-hmac-secret=assistant-contract-audit-secret",
    "ai-assistant.provider.mode=LOCAL_DETERMINISTIC",
    "identity.workload-token=assistant-contract-workload-token"
})
@AutoConfigureMockMvc
class DocumentSummaryContractTest {
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MeterRegistry metrics;
    @MockitoBean private AssistantAccessService access;
    @MockitoBean private AssistantJournalClient profile;
    @MockitoBean private AssistantVaultClient vault;

    @Test
    void returnsRedactedSummaryAfterPersistingAuditAndRecordingMetric() throws Exception {
        UUID document = UUID.fromString("abcdefab-cdef-abcd-efab-cdefabcdefab");
        UUID chunk = UUID.fromString("abcdefab-cdef-abcd-efab-cdefabcdefab");
        AssistantSubject subject = new AssistantSubject(UUID.randomUUID(), UUID.randomUUID(), "PASSWORD", "a".repeat(64));
        when(access.authenticate(anyString())).thenReturn(subject);
        when(profile.personalization(subject))
                .thenReturn(new AssistantJournalClient.PersonalizationSnapshot(true, true, List.of("DOCUMENTS")));
        when(vault.evidence(eq(subject), eq(document), anyInt())).thenReturn(new AssistantVaultClient.Evidence(
                document, 0L, "Contact user@example.com on Tuesday.".length(), List.of(new AssistantVaultClient.Chunk(0, chunk, "Contact user@example.com on Tuesday."))));
        mvc.perform(post("/api/v1/assistant/documents/{id}/summary", document)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer synthetic")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"maxOutputTokens\":128}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.generated").value(true))
                .andExpect(jsonPath("$.documentVersion").value(0))
                .andExpect(jsonPath("$.sourceChunkIds[0]").value(chunk.toString()))
                .andExpect(jsonPath("$.content").value(org.hamcrest.Matchers.containsString("[REDACTED_EMAIL]")));
        var row = jdbc.queryForMap("select prompt_template_id, retrieved_context_ids, provider_id, output_summary from assistant_request_audit_event");
        assertThat(row.get("PROMPT_TEMPLATE_ID")).isEqualTo("assistant-document-summary-v1");
        assertThat(row.get("RETRIEVED_CONTEXT_IDS").toString()).contains(document.toString(), chunk.toString());
        assertThat(row.get("PROVIDER_ID")).isEqualTo("local-deterministic");
        assertThat(row.get("OUTPUT_SUMMARY")).isEqualTo("DOCUMENT_SUMMARY");
        assertThat(metrics.get("lifeos.ai_assistant.document_summary").tag("outcome", "DOCUMENT_SUMMARY").timer().count())
                .isGreaterThan(0);
    }
}
