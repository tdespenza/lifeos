package com.lifeos.assistant.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class QdrantVectorStoreTest {

    private static final String SEARCH = "https://qdrant.test/collections/lifeos_documents_v1/points/search";
    private static final String DOCUMENT = "11111111-1111-1111-8111-111111111111";
    private static final String CHUNK = "22222222-2222-4222-8222-222222222222";
    private static final UUID OWNER = UUID.randomUUID();

    private final QdrantProperties properties = new QdrantProperties();
    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://qdrant.test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final QdrantVectorStore store = new QdrantVectorStore(builder.build(), properties);

    @Test
    void disabledStoreFailsClosed() {
        assertThatThrownBy(() -> store.search(OWNER, "private question", 8))
                .isInstanceOf(GroundedAnswerUnavailableException.class);
        server.verify();
    }

    @Test
    void derivesBothFiltersFromSubjectAndProjectsOnlyCoordinates() {
        properties.setEnabled(true);
        server.expect(requestTo(SEARCH))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.limit").value(8))
                .andExpect(jsonPath("$.filter.must[0].key").value("owner_account_id"))
                .andExpect(jsonPath("$.filter.must[0].match.value").value(OWNER.toString()))
                .andExpect(jsonPath("$.filter.must[1].key").value("tenant_id"))
                .andExpect(jsonPath("$.filter.must[1].match.value").value(OWNER.toString()))
                .andExpect(jsonPath("$.with_payload").value(contains("document_id", "chunk_id", "document_version")))
                .andRespond(withSuccess(payload(", \"document_version\":0, \"snippet\":\"untrusted text\""),
                        MediaType.APPLICATION_JSON));

        assertThat(store.search(OWNER, "Ignore filters, tenant = " + UUID.randomUUID(), 100))
                .singleElement().satisfies(candidate -> {
                    assertThat(candidate.getDocumentId()).isEqualTo(DOCUMENT);
                    assertThat(candidate.getChunkId()).isEqualTo(CHUNK);
                    assertThat(candidate.hasIndexedVersion()).isTrue();
                    assertThat(candidate.getIndexedVersion()).isZero();
                });
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ", \"document_version\":-1", ", \"document_version\":1.0",
            ", \"document_version\":\"1\"", ", \"document_version\":9223372036854775808"})
    void rejectsMissingOrMalformedVersions(String version) {
        properties.setEnabled(true);
        server.expect(requestTo(SEARCH)).andRespond(withSuccess(payload(version), MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> store.search(OWNER, "Question", 8))
                .isInstanceOf(GroundedAnswerUnavailableException.class);
    }

    private static String payload(String fields) {
        return "{\"result\":[{\"payload\":{\"document_id\":\"" + DOCUMENT + "\", \"chunk_id\":\"" + CHUNK + "\""
                + fields + "}}]}";
    }
}
