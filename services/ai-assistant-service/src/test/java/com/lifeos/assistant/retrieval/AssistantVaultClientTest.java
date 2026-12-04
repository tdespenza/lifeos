package com.lifeos.assistant.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.lifeos.assistant.authorization.AssistantSubject;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class AssistantVaultClientTest {
    @Test
    void validatesEnvelopeAndRejectsMissingVersion() {
        var builder = RestClient.builder().baseUrl("http://localhost");
        var server = MockRestServiceServer.bindTo(builder).build();
        var properties = new AssistantVaultProperties();
        properties.setWorkloadToken("test-workload-token");
        var client = new AssistantVaultClient(builder.build(), properties, JsonMapper.builder().build());
        var subject = new AssistantSubject(UUID.randomUUID(), UUID.randomUUID(), "PASSWORD", "a".repeat(64));
        UUID document = UUID.randomUUID();
        UUID chunk = UUID.randomUUID();
        server.expect(header("X-LifeOS-Workload-Identity", "ai-assistant-service"))
                .andRespond(withSuccess("{\"documentId\":\"" + document
                        + "\",\"documentVersion\":0,\"totalCharacters\":5,\"chunks\":[{\"ordinal\":0,\"chunkId\":\"" + chunk
                        + "\",\"text\":\"hello\"}]}", MediaType.APPLICATION_JSON));
        assertThat(client.evidence(subject, document, 5).chunks().getFirst().chunkId()).isEqualTo(chunk);
        server.reset();
        server.expect(header("X-LifeOS-Workload-Identity", "ai-assistant-service"))
                .andRespond(withSuccess("{\"documentId\":\"" + document
                        + "\",\"chunks\":[{\"ordinal\":0,\"chunkId\":\"" + chunk
                        + "\",\"text\":\"hello\"}]}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.evidence(subject, document, 5))
                .isInstanceOf(GroundedAnswerUnavailableException.class);
        server.verify();
        server.reset();
        server.expect(header("X-LifeOS-Workload-Identity", "ai-assistant-service"))
                .andRespond(withSuccess("{\"documentId\":\"" + document
                        + "\",\"documentVersion\":0,\"totalCharacters\":6,\"chunks\":[{\"ordinal\":0,\"chunkId\":\"" + chunk
                        + "\",\"text\":\"hello\"}]}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.evidence(subject, document, 10))
                .isInstanceOf(GroundedAnswerUnavailableException.class);
        server.verify();
        client.close();
    }

    @Test
    void boundsAStalledEvidenceCall() {
        var builder = RestClient.builder().baseUrl("http://localhost");
        var server = MockRestServiceServer.bindTo(builder).build();
        var properties = new AssistantVaultProperties();
        properties.setWorkloadToken("test-workload-token");
        properties.setConnectTimeout(Duration.ofMillis(100));
        properties.setReadTimeout(Duration.ofMillis(100));
        var client = new AssistantVaultClient(builder.build(), properties, JsonMapper.builder().build());
        server.expect(header("X-LifeOS-Workload-Identity", "ai-assistant-service")).andRespond(request -> {
            try { Thread.sleep(5000); } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", exception);
            }
            throw new IOException("unexpected completion");
        });
        var subject = new AssistantSubject(UUID.randomUUID(), UUID.randomUUID(), "PASSWORD", "a".repeat(64));
        long started = System.nanoTime();
        assertThatThrownBy(() -> client.evidence(subject, UUID.randomUUID(), 100))
                .isInstanceOf(GroundedAnswerUnavailableException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        client.close();
    }
}
