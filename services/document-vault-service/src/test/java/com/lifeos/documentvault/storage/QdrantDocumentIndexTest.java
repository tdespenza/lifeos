package com.lifeos.documentvault.storage;

import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;

import com.lifeos.documentvault.config.QdrantDocumentProperties;
import com.lifeos.documentvault.domain.DocumentClassification;
import com.lifeos.documentvault.domain.DocumentMetadata;
import com.lifeos.documentvault.domain.DocumentSource;
import com.lifeos.documentvault.domain.VaultDocument;
import com.lifeos.documentvault.service.DocumentVaultMetrics;
import java.time.Instant;
import java.net.SocketTimeoutException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class QdrantDocumentIndexTest {

    @Test
    void disabledIndexDoesNotCallVectorInfrastructure() {
        QdrantDocumentProperties properties = new QdrantDocumentProperties();
        QdrantDocumentIndex index = new QdrantDocumentIndex(
                RestClient.builder().build(), properties, mock(DocumentVaultMetrics.class));

        index.index(document(), "private evidence");
    }

    @Test
    void createsCollectionAndUpsertsOwnerScopedBoundedChunks() {
        QdrantDocumentProperties properties = new QdrantDocumentProperties();
        properties.setEnabled(true);
        RestClient.Builder builder = RestClient.builder().baseUrl("https://qdrant.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        QdrantDocumentIndex index = new QdrantDocumentIndex(builder.build(), properties, mock(DocumentVaultMetrics.class));
        server.expect(requestTo("https://qdrant.test/collections/lifeos_documents_v1"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.vectors.size").value(32))
                .andExpect(jsonPath("$.vectors.distance").value("Cosine"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://qdrant.test/collections/lifeos_documents_v1/points?wait=true"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.points[0].payload.document_id").value(document().getId().toString()))
                .andExpect(jsonPath("$.points[0].payload.owner_account_id").value(document().getOwnerAccountId().toString()))
                .andExpect(jsonPath("$.points[0].payload.tenant_id").value(document().getTenantId()))
                .andExpect(jsonPath("$.points[0].payload.snippet").value("private evidence"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        index.index(document(), "private evidence");

        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner_account_id", "tenant_id"})
    void searchFiltersScopeAndRejectsForgedPayload(String forgedField) {
        QdrantDocumentProperties properties = new QdrantDocumentProperties();
        properties.setEnabled(true);
        RestClient.Builder builder = RestClient.builder().baseUrl("https://qdrant.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        QdrantDocumentIndex index = new QdrantDocumentIndex(builder.build(), properties, mock(DocumentVaultMetrics.class));
        VaultDocument document = document();
        String owner = document.getOwnerAccountId().toString();
        String tenant = document.getTenantId();
        server.expect(requestTo("https://qdrant.test/collections/lifeos_documents_v1/points/search"))
                .andExpect(jsonPath("$.limit").value(100))
                .andExpect(jsonPath("$.filter.must[0].key").value("owner_account_id"))
                .andExpect(jsonPath("$.filter.must[0].match.value").value(owner))
                .andExpect(jsonPath("$.filter.must[1].key").value("tenant_id"))
                .andExpect(jsonPath("$.filter.must[1].match.value").value(tenant))
                .andRespond(withSuccess("""
                        {"result":[{"score":0.9,"payload":{"document_id":"22222222-2222-4222-8222-222222222222",
                        "owner_account_id":"%s","tenant_id":"%s","document_version":0}}]}
                        """.formatted(forgedField.equals("owner_account_id") ? UUID.randomUUID() : owner,
                                forgedField.equals("tenant_id") ? "forged" : tenant), MediaType.APPLICATION_JSON));
        assertThat(index.search(document.getOwnerAccountId(), document.getTenantId(), "evidence").status())
                .isEqualTo(QdrantDocumentIndex.Status.UNAVAILABLE);
        server.verify();
    }

    @Test
    void searchReturnsBoundedVersionedCandidates() {
        QdrantDocumentProperties properties = new QdrantDocumentProperties();
        properties.setEnabled(true);
        properties.setMaxSearchCandidates(1);
        RestClient.Builder builder = RestClient.builder().baseUrl("https://qdrant.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        QdrantDocumentIndex index = new QdrantDocumentIndex(builder.build(), properties, mock(DocumentVaultMetrics.class));
        VaultDocument document = document();
        String point = """
                {"score":0.9,"payload":{"document_id":"%s","owner_account_id":"%s",
                "tenant_id":"%s","document_version":0}}
                """.formatted(document.getId(), document.getOwnerAccountId(), document.getTenantId());
        server.expect(requestTo("https://qdrant.test/collections/lifeos_documents_v1/points/search"))
                .andExpect(jsonPath("$.with_payload[0]").value("document_id"))
                .andRespond(withSuccess("{\"result\":[" + point + "]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://qdrant.test/collections/lifeos_documents_v1/points/search"))
                .andRespond(withSuccess("{\"result\":[" + point + "," + point + "]}", MediaType.APPLICATION_JSON));
        var result = index.search(document.getOwnerAccountId(), document.getTenantId(), "evidence");
        assertThat(result.status()).isEqualTo(QdrantDocumentIndex.Status.AVAILABLE);
        assertThat(result.truncated()).isTrue();
        assertThat(result.candidates()).containsExactly(new QdrantDocumentIndex.Candidate(document.getId(), 0, 0.9));
        var tooMany = index.search(document.getOwnerAccountId(), document.getTenantId(), "evidence");
        assertThat(tooMany.status()).isEqualTo(QdrantDocumentIndex.Status.UNAVAILABLE);
        assertThat(tooMany.candidates()).isEmpty();
        server.verify();
    }

    @Test
    void timeoutMalformedAndOversizedResponsesAreUnavailable() {
        QdrantDocumentProperties properties = new QdrantDocumentProperties();
        properties.setEnabled(true);
        properties.setMaxSearchCandidates(1);
        RestClient.Builder builder = RestClient.builder().baseUrl("https://qdrant.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        QdrantDocumentIndex index = new QdrantDocumentIndex(builder.build(), properties, mock(DocumentVaultMetrics.class));
        VaultDocument document = document();
        server.expect(requestTo("https://qdrant.test/collections/lifeos_documents_v1/points/search"))
                .andRespond(withException(new SocketTimeoutException("timeout")));
        server.expect(requestTo("https://qdrant.test/collections/lifeos_documents_v1/points/search"))
                .andRespond(withSuccess("{\"result\":{}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://qdrant.test/collections/lifeos_documents_v1/points/search"))
                .andRespond(withSuccess(" ".repeat(2048) + "{\"result\":[]}", MediaType.APPLICATION_JSON));
        assertThat(index.search(document.getOwnerAccountId(), document.getTenantId(), "evidence").status())
                .isEqualTo(QdrantDocumentIndex.Status.UNAVAILABLE);
        assertThat(index.search(document.getOwnerAccountId(), document.getTenantId(), "evidence").status())
                .isEqualTo(QdrantDocumentIndex.Status.UNAVAILABLE);
        assertThat(index.search(document.getOwnerAccountId(), document.getTenantId(), "evidence").status())
                .isEqualTo(QdrantDocumentIndex.Status.UNAVAILABLE);
        server.verify();
    }

    @Test
    void disabledSearchReportsItsState() {
        QdrantDocumentIndex index = new QdrantDocumentIndex(RestClient.builder().build(),
                new QdrantDocumentProperties(), mock(DocumentVaultMetrics.class));
        assertThat(index.search(document().getOwnerAccountId(), document().getTenantId(), "evidence").status())
                .isEqualTo(QdrantDocumentIndex.Status.DISABLED);
    }

    private static VaultDocument document() {
        UUID owner = UUID.fromString("11111111-1111-1111-8111-111111111111");
        return new VaultDocument(
                UUID.fromString("22222222-2222-4222-8222-222222222222"),
                owner,
                "personal:" + owner,
                "local:22222222-2222-4222-8222-222222222222:33333333-3333-4333-8333-333333333333",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                16,
                "text/plain",
                new DocumentMetadata("Evidence", java.util.List.of(), Instant.now(), DocumentSource.UPLOAD,
                        DocumentClassification.PRIVATE),
                Instant.now());
    }
}
