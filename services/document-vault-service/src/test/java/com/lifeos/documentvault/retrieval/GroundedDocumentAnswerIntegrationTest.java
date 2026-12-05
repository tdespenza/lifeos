package com.lifeos.documentvault.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lifeos.assistant.api.AssistantController;
import com.lifeos.assistant.api.AssistantExceptionHandler;
import com.lifeos.assistant.audit.AssistantAuditService;
import com.lifeos.assistant.authorization.AssistantAccessService;
import com.lifeos.assistant.authorization.AssistantSubject;
import com.lifeos.assistant.config.AiAssistantProperties;
import com.lifeos.assistant.journal.AssistantJournalClient;
import com.lifeos.assistant.observability.CorrelationIdFilter;
import com.lifeos.assistant.provider.AssistantGenerationService;
import com.lifeos.assistant.retrieval.AssistantVaultEvidenceClient;
import com.lifeos.assistant.retrieval.GroundedQuestionService;
import com.lifeos.assistant.retrieval.QdrantProperties;
import com.lifeos.assistant.retrieval.QdrantVectorStore;
import com.lifeos.assistant.safety.AssistantPromptSafetyService;
import com.lifeos.documentvault.authorization.DocumentVaultAccessService;
import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationDenied;
import com.lifeos.documentvault.authorization.DocumentVaultAuthorizationDependencyUnavailable;
import com.lifeos.documentvault.authorization.DocumentVaultSubject;
import com.lifeos.documentvault.config.QdrantDocumentProperties;
import com.lifeos.documentvault.domain.DocumentClassification;
import com.lifeos.documentvault.domain.DocumentMetadata;
import com.lifeos.documentvault.domain.DocumentSource;
import com.lifeos.documentvault.domain.VaultDocument;
import com.lifeos.documentvault.domain.VaultDocumentRepository;
import com.lifeos.documentvault.observability.RequestContext;
import com.lifeos.documentvault.service.DocumentVaultManagementService;
import com.lifeos.documentvault.service.DocumentVaultMetrics;
import com.lifeos.documentvault.service.DocumentView;
import com.lifeos.documentvault.storage.DocumentChunks;
import com.lifeos.documentvault.storage.DocumentObjectStore;
import com.lifeos.documentvault.storage.QdrantDocumentIndex;
import com.lifeos.grpc.document.v1.DocumentCandidate;
import com.lifeos.grpc.document.v1.DocumentRetrievalServiceGrpc;
import com.lifeos.grpc.document.v1.ResolveCandidatesRequest;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:grounded-evidence;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.datasource.password=grounded-evidence-test-password",
    "document-vault.storage.local-root=${java.io.tmpdir}/lifeos-190-vault-${random.uuid}",
    "spring.config.location=classpath:/application-test.yml",
    "management.endpoints.web.exposure.include=prometheus",
    "management.endpoint.prometheus.access=unrestricted",
    "management.tracing.sampling.probability=1.0",
    "management.otlp.tracing.export.enabled=false"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class GroundedDocumentAnswerIntegrationTest {

    private static final String WORKLOAD_TOKEN = "fixture-workload-token";
    private static final String BEARER = "Bearer synthetic-end-user";
    private static final String PROOF = "a".repeat(64);
    private static final String TEXT = "Project Atlas budget is 500 credits.";
    private static final String QUESTION = "What is the Atlas budget?";

    @Autowired private DocumentVaultManagementService vault;
    @Autowired private DocumentEvidenceService evidence;
    @Autowired private VaultDocumentRepository documents;
    @Autowired private DocumentObjectStore objects;
    @Autowired private DocumentChunks chunks;
    @Autowired private DocumentVaultMetrics vaultMetrics;
    @Autowired private ObservationRegistry observations;
    @Autowired private Tracer tracer;
    @Autowired private MockMvc actuator;
    @MockitoBean private DocumentVaultAccessService vaultAccess;
    @MockitoBean private QdrantDocumentIndex index;
    private final UUID correlation = UUID.randomUUID();
    private final DocumentVaultSubject owner =
            new DocumentVaultSubject(UUID.randomUUID(), UUID.randomUUID(), "PASSWORD", PROOF);
    private final AssistantGenerationService provider = mock(AssistantGenerationService.class);
    private final List<DocumentCandidate> projected = new ArrayList<>();

    private Server server;
    private ManagedChannel channel;
    private MockRestServiceServer qdrant;
    private MockRestServiceServer projection;
    private boolean collectionReady;
    private MockMvc http;
    private String expectedTrace;

    @BeforeEach
    void startIsolatedFlow() throws IOException {
        var grpc = new DocumentEvidenceGrpcService(WORKLOAD_TOKEN, evidence, observations);
        String address = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(address).addService(grpc).intercept(grpc).build().start();
        channel = InProcessChannelBuilder.forName(address).build();
        var beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("evidenceStub", DocumentRetrievalServiceGrpc.newBlockingStub(channel));
        var client = new AssistantVaultEvidenceClient(
                beanFactory.getBeanProvider(DocumentRetrievalServiceGrpc.DocumentRetrievalServiceBlockingStub.class),
                WORKLOAD_TOKEN, observations);

        when(vaultAccess.authenticate(BEARER)).thenAnswer(ignored -> {
            assertThat(RequestContext.CORRELATION_ID.get()).isEqualTo(correlation.toString());
            assertThat(tracer.currentSpan().context().traceId()).isEqualTo(expectedTrace);
            return owner;
        });
        var assistantSubject = new AssistantSubject(owner.accountId(), owner.sessionId(), "PASSWORD", PROOF);
        var assistantAccess = mock(AssistantAccessService.class);
        when(assistantAccess.authenticate(BEARER)).thenReturn(assistantSubject);
        var profile = mock(AssistantJournalClient.class);
        when(profile.personalization(assistantSubject))
                .thenReturn(new AssistantJournalClient.PersonalizationSnapshot(true, true, List.of("DOCUMENTS")));

        var builder = RestClient.builder().baseUrl("https://qdrant.test");
        qdrant = MockRestServiceServer.bindTo(builder).build();
        var vectorProperties = new QdrantProperties();
        vectorProperties.setEnabled(true);
        vectorProperties.setMaxResults(32);
        var mapper = JsonMapper.builder().build();
        var vector = new QdrantVectorStore(controlled(builder.build()), vectorProperties, mapper, observations);
        var properties = new AiAssistantProperties();
        var audit = mock(AssistantAuditService.class);
        var answers = new GroundedQuestionService(vector, new AssistantPromptSafetyService(properties),
                provider, audit, properties, profile, client);
        http = MockMvcBuilders.standaloneSetup(new AssistantController(
                        assistantAccess, null, audit, answers, null, null, null, null, null))
                .addFilters(new CorrelationIdFilter())
                .setControllerAdvice(new AssistantExceptionHandler())
                .build();

        var writeBuilder = RestClient.builder().baseUrl("https://projection.test");
        projection = MockRestServiceServer.bindTo(writeBuilder).build();
        var projectionProperties = new QdrantDocumentProperties();
        projectionProperties.setEnabled(true);
        var writer = new QdrantDocumentIndex(controlled(writeBuilder.build()), projectionProperties, vaultMetrics, chunks);
        when(index.isEnabled()).thenReturn(true);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            VaultDocument document = invocation.getArgument(0);
            Supplier<String> source = invocation.getArgument(1);
            writer.index(document, source);
            return null;
        }).when(index).index(any(), any());
    }

    private static RestClient.Builder controlled(RestClient rest) {
        // Keep MockRestServiceServer's request factory when production supplies its JDK one.
        var builder = mock(RestClient.Builder.class);
        when(builder.baseUrl(anyString())).thenReturn(builder);
        when(builder.requestFactory(any())).thenReturn(builder);
        when(builder.build()).thenReturn(rest);
        return builder;
    }

    private void expectProjection(boolean success) {
        String collection = "https://projection.test/collections/lifeos_documents_v1";
        if (!collectionReady) {
            projection.expect(requestTo(collection)).andRespond(withSuccess());
        }
        projection.expect(requestTo(collection + "/points?wait=true"))
                .andExpect(request -> {
                    if (success) {
                        var body = JsonMapper.builder().build().readTree(((MockClientHttpRequest) request).getBodyAsString());
                        for (var point : body.path("points")) {
                            var payload = point.path("payload");
                            projected.add(candidate(UUID.fromString(payload.path("document_id").asText()),
                                    payload.path("document_version").asLong(),
                                    UUID.fromString(payload.path("chunk_id").asText())));
                        }
                    }
                })
                .andRespond(success ? withSuccess() : withServerError());
        collectionReady = success;
    }

    private void checkProjection() {
        projection.verify();
        projection.reset();
    }

    @AfterEach
    void stopIsolatedFlow() {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (server != null) {
            server.shutdownNow();
        }
        verifyNoInteractions(provider);
    }

    @Test
    void returnsOnlyCurrentOwnedSourceAndDegradesWhenTheObjectDisappears() throws Exception {
        var own = upload(owner, TEXT);
        var ownChunk = projected.getLast();
        var stranger = new DocumentVaultSubject(UUID.randomUUID(), UUID.randomUUID(), "PASSWORD", PROOF);
        upload(stranger, "Project Atlas budget is 999 stolen credits.");
        var strangerChunk = projected.getLast();
        var otherTenant = new VaultDocument(UUID.randomUUID(), owner.accountId(), "another-tenant",
                "local:foreign:opaque", "0".repeat(64), 99, "text/plain", metadata("Foreign"), "", Instant.now());
        documents.saveAndFlush(otherTenant);

        search(strangerChunk, candidate(otherTenant.getId(), 0, UUID.randomUUID()),
                candidate(UUID.randomUUID(), 0, UUID.randomUUID()),
                candidate(own.id(), 0, UUID.randomUUID()), ownChunk);
        question(QUESTION).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(own.id().toString()))
                .andExpect(jsonPath("$.sourceDocumentIds.length()").value(1))
                .andExpect(jsonPath("$.evidenceSufficient").value(false))
                .andExpect(jsonPath("$.providerId").value("NONE"))
                .andExpect(jsonPath("$.content").value(containsString(TEXT)))
                .andExpect(jsonPath("$.content").value(containsString("insufficient evidence")))
                .andExpect(content().string(not(containsString("fabricated vector text"))))
                .andExpect(content().string(not(containsString("999 stolen"))));

        search(ownChunk);
        question("What is the Atlas budget for zebras?").andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds").isEmpty())
                .andExpect(jsonPath("$.content").value(containsString("not find enough")));

        objects.delete(documents.findById(own.id()).orElseThrow().getObjectReference());
        search(ownChunk);
        expectUnavailable(question(QUESTION));
        String scrape = metrics();
        assertMetric(scrape, "lifeos_document_vault_source_storage", "success");
        assertMetric(scrape, "lifeos_document_vault_source_storage", "unavailable");
        assertMetric(scrape, "lifeos_assistant_grounding_vector", "success");
        assertThat(scrape).doesNotContain(own.id().toString(), TEXT, BEARER);
        qdrant.verify();
    }

    @Test
    void committedMetadataRejectsStaleCandidatesAndMatchingReplayRepairsProjection() throws Exception {
        var document = upload(owner, TEXT);
        var initial = projected.getLast();
        expectProjection(false);
        var updated = vault.updateMetadata(owner, document.id(), 0, metadata("Updated"), "metadata-replay-key");
        checkProjection();
        assertThat(updated.document().version()).isEqualTo(1);

        search(initial);
        question(QUESTION).andExpect(status().isOk()).andExpect(jsonPath("$.sourceDocumentIds").isEmpty());

        expectProjection(true);
        var replay = vault.updateMetadata(owner, document.id(), 0, metadata("Updated"), "metadata-replay-key");
        checkProjection();
        assertThat(replay.document()).isEqualTo(updated.document());
        assertThat(replay.replayed()).isTrue();
        var current = projected.getLast();
        assertThat(current.getIndexedVersion()).isEqualTo(1);
        search(initial, current);
        question(QUESTION).andExpect(status().isOk()).andExpect(jsonPath("$.content").value(containsString(TEXT)));
        qdrant.verify();
    }

    @Test
    void rechecksReadAuthorizationAndFailsClosedForDownstreamOutages() throws Exception {
        upload(owner, TEXT);
        var chunk = projected.getLast();
        AtomicInteger reads = new AtomicInteger();
        doAnswer(ignored -> {
            if (reads.incrementAndGet() == 2) {
                throw new DocumentVaultAuthorizationDenied();
            }
            return null;
        }).when(vaultAccess).authorize(eq(owner), eq("document:read"), any());
        search(chunk);
        question(QUESTION).andExpect(status().isOk()).andExpect(jsonPath("$.sourceDocumentIds").isEmpty());

        doThrow(new DocumentVaultAuthorizationDependencyUnavailable())
                .when(vaultAccess).authorize(eq(owner), eq("document:read"), any());
        search(chunk);
        expectUnavailable(question(QUESTION));

        doThrow(new DocumentVaultAuthorizationDependencyUnavailable()).when(vaultAccess).authenticate(BEARER);
        search(chunk);
        expectUnavailable(question(QUESTION));

        qdrant.expect(ignored -> {}).andRespond(withServerError());
        expectUnavailable(question(QUESTION));

        server.shutdownNow();
        search(chunk);
        expectUnavailable(question(QUESTION));
        String scrape = metrics();
        assertMetric(scrape, "lifeos_assistant_grounding_vector", "unavailable");
        assertMetric(scrape, "lifeos_assistant_grounding_vault", "unavailable");
        assertMetric(scrape, "lifeos_document_vault_evidence_identity", "unavailable");
        assertMetric(scrape, "lifeos_document_vault_evidence_identity", "denied");
    }

    @Test
    void rejectsMissingWorkloadCredentialBeforeEndUserValidation() {
        var request = ResolveCandidatesRequest.newBuilder()
                .addCandidates(candidate(UUID.randomUUID(), 0, UUID.randomUUID())).build();
        assertThatThrownBy(() -> DocumentRetrievalServiceGrpc.newBlockingStub(channel).resolveCandidates(request))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        failure -> assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));
        verifyNoInteractions(vaultAccess);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LIFEOS_GROUNDING_BENCHMARK", matches = "1")
    void boundedBatchBenchmark() throws Exception {
        // All 32 candidates refer to one object. Distinct source UUIDs are unnecessary to verify
        // per-object deduplication and the aggregate response bound.
        String content = "atlas budget ".repeat(5_000);
        upload(owner, content);
        var candidates = projected.stream().limit(32).toArray(DocumentCandidate[]::new);
        assertThat(candidates).hasSize(32);
        long[] times = new long[30];
        for (int i = -10; i < times.length; i++) {
            search(candidates);
            long started = System.nanoTime();
            question(QUESTION, 32).andExpect(status().isOk())
                    .andExpect(jsonPath("$.sourceDocumentIds.length()").value(1));
            if (i >= 0) {
                times[i] = System.nanoTime() - started;
            }
        }
        Arrays.sort(times);
        System.out.printf("Grounding benchmark candidates=%d source_bytes=%d samples=%d p50_ms=%.2f p95_ms=%.2f%n",
                candidates.length, content.length(), times.length,
                times[14] / 1_000_000.0, times[28] / 1_000_000.0);
    }

    private void search(DocumentCandidate... candidates) {
        String points = Arrays.stream(candidates).map(candidate -> """
                {"payload":{"document_id":"%s","chunk_id":"%s","document_version":%d,"snippet":"fabricated vector text"}}
                """.formatted(candidate.getDocumentId(), candidate.getChunkId(), candidate.getIndexedVersion()))
                .collect(Collectors.joining(","));
        qdrant.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.filter.must[0].match.value").value(owner.accountId().toString()))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.filter.must[1].match.value").value(owner.tenantId()))
                .andRespond(withSuccess("{\"result\":[" + points + "]}", MediaType.APPLICATION_JSON));
    }

    private ResultActions question(String query) throws Exception {
        return question(query, 8);
    }

    private ResultActions question(String query, int limit) throws Exception {
        var span = tracer.nextSpan().name("grounding.integration.request").start();
        expectedTrace = span.context().traceId();
        try (var scope = tracer.withSpan(span)) {
            var response = http.perform(post("/api/v1/assistant/grounded-questions")
                    .header(HttpHeaders.AUTHORIZATION, BEARER)
                    .header("X-Correlation-ID", correlation.toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"query\":\"" + query + "\",\"maxSources\":" + limit + "}"));
            qdrant.verify();
            qdrant.reset();
            return response;
        } finally {
            span.end();
        }
    }

    private String metrics() throws Exception {
        return actuator.perform(get("/actuator/prometheus")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static void assertMetric(String scrape, String metric, String outcome) {
        assertThat(scrape.lines()).anyMatch(line -> line.startsWith(metric + "_seconds_count{")
                && line.contains("outcome=\"" + outcome + "\""));
    }

    private void expectUnavailable(ResultActions response) throws Exception {
        response.andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("GROUNDED_ANSWER_UNAVAILABLE"))
                .andExpect(jsonPath("$.retryable").value(true))
                .andExpect(content().string(not(containsString(TEXT))));
    }

    private DocumentView upload(DocumentVaultSubject subject, String text) {
        expectProjection(true);
        var result = vault.upload(subject, new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),
                "text/plain", metadata("Uploaded"), UUID.randomUUID().toString());
        checkProjection();
        return result.document();
    }

    private static DocumentMetadata metadata(String title) {
        return new DocumentMetadata(title, List.of(), null, DocumentSource.UPLOAD, DocumentClassification.PRIVATE);
    }

    private static DocumentCandidate candidate(UUID id, long version, UUID chunk) {
        return DocumentCandidate.newBuilder().setDocumentId(id.toString())
                .setIndexedVersion(version).setChunkId(chunk.toString()).build();
    }
}
