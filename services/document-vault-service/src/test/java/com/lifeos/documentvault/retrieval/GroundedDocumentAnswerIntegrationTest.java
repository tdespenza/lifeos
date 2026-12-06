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
import com.lifeos.grpc.document.v1.ResolveCandidatesResponse;
import com.lifeos.grpc.document.v1.VerifiedDocumentExcerpt;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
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
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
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
    private final StaticListableBeanFactory evidenceStubs = new StaticListableBeanFactory();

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
        startEvidenceServer(ServerInterceptors.intercept(grpc, grpc));
        var client = new AssistantVaultEvidenceClient(
                evidenceStubs.getBeanProvider(DocumentRetrievalServiceGrpc.DocumentRetrievalServiceBlockingStub.class),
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
            LongSupplier currentVersion = invocation.getArgument(2);
            writer.index(document, source, currentVersion);
            return null;
        }).when(index).index(any(), any(), any());
    }

    private void startEvidenceServer(ServerServiceDefinition service) throws IOException {
        String address = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(address).addService(service).build().start();
        channel = InProcessChannelBuilder.forName(address).build();
        evidenceStubs.addBean("evidenceStub", DocumentRetrievalServiceGrpc.newBlockingStub(channel));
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
        projection.expect(requestTo(collection + "/points?wait=true&ordering=strong"))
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

    private void expectPruning(String documentId, long currentVersion) {
        projection.expect(requestTo("https://projection.test/collections/lifeos_documents_v1"
                        + "/points/delete?wait=true&ordering=strong"))
                .andExpect(request -> {
                    var body = JsonMapper.builder().build().readTree(((MockClientHttpRequest) request).getBodyAsString());
                    var filters = body.path("filter").path("must");
                    assertThat(filters.get(0).path("match").path("value").asText()).isEqualTo(documentId);
                    assertThat(filters.get(3).path("range").path("lt").asLong()).isEqualTo(currentVersion);
                    projected.removeIf(point -> point.getDocumentId().equals(documentId)
                            && point.getIndexedVersion() < currentVersion);
                })
                .andRespond(withSuccess());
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
                .andExpect(jsonPath("$.content").value(containsString("[Source " + own.id() + "]\n" + TEXT)))
                .andExpect(jsonPath("$.content").value(containsString("insufficient evidence")))
                .andExpect(content().string(not(containsString("fabricated vector text"))))
                .andExpect(content().string(not(containsString("999 stolen"))));

        search(ownChunk);
        question("How much money did we set aside for Atlas?", 8, 256).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(own.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(TEXT)));

        search(ownChunk);
        question("What is the Atlas budget for zebras?").andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds").isEmpty())
                .andExpect(jsonPath("$.evidenceSufficient").value(false))
                .andExpect(jsonPath("$.degraded").value(true))
                .andExpect(jsonPath("$.content").value(containsString("not find enough")));

        var missing = upload(owner, "Atlas budget from another authorized source.");
        objects.delete(documents.findById(missing.id()).orElseThrow().getObjectReference());
        search(ownChunk, projected.getLast());
        expectUnavailable(question(QUESTION))
                .andExpect(content().string(not(containsString(own.id().toString()))));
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
        expectPruning(document.id().toString(), 1);
        var replay = vault.updateMetadata(owner, document.id(), 0, metadata("Updated"), "metadata-replay-key");
        checkProjection();
        assertThat(replay.document()).isEqualTo(updated.document());
        assertThat(replay.replayed()).isTrue();
        assertThat(projected).singleElement().satisfies(current ->
                assertThat(current.getIndexedVersion()).isEqualTo(1));
        // The old point was first for the same text and would otherwise use the only search slot.
        search(1, projected.getFirst());
        question(QUESTION, 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(TEXT)));
        qdrant.verify();
    }

    @Test
    void fitsThePublishedRenewalQuestionAndItsSourceLabelInTheDashboardBudget() throws Exception {
        String fact = "The agreement renews on June 15, 2027.";
        String padding = "The appendix contains previous correspondence. ";
        String text = (padding.repeat(23) + fact + " " + padding.repeat(23)).substring(0, 1600);
        var document = upload(owner, text);

        String query = "What did I write about the renewal date?";
        search(projected.getFirst());
        question(query, 8, 256).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString("[Source " + document.id() + "]\n" + fact)))
                .andExpect(jsonPath("$.content").value(not(containsString("previous correspondence"))))
                .andExpect(result -> assertThat(JsonMapper.builder().build()
                        .readTree(result.getResponse().getContentAsString()).path("content").asText().length())
                        .isLessThanOrEqualTo(256 * 4));

        search(projected.getFirst());
        question(query, 8, 8).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("GROUNDED_ANSWER_BUDGET_TOO_SMALL"))
                .andExpect(jsonPath("$.message").value(containsString("Increase maxOutputTokens")))
                .andExpect(content().string(not(containsString(document.id().toString()))));
    }

    @ParameterizedTest
    @MethodSource("ordinaryDocumentQuestions")
    void returnsABoundedCitedPassageForOrdinaryQuestions(
            String query, String text, String expected, int outputTokens) throws Exception {
        var document = upload(owner, text);
        search(projected.getFirst());

        question(query, 8, outputTokens).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString("[Source " + document.id() + "]\n" + expected)))
                .andExpect(jsonPath("$.evidenceSufficient").value(false))
                .andExpect(result -> assertThat(JsonMapper.builder().build().readTree(
                        result.getResponse().getContentAsString()).path("content").asText().length())
                        .isLessThanOrEqualTo(outputTokens * 4));
    }

    private static Stream<Arguments> ordinaryDocumentQuestions() {
        String dateQuestion = "What did I write about the renewal date?";
        String shortFact = "The renewal date is June 15 2027.";
        String withBackground = (shortFact + " Archived correspondence " + "from the signed lease ".repeat(80)).substring(0, 1600);
        return Stream.of(
                Arguments.of(dateQuestion, "Renewal date: 06/15/2027", "Renewal date: 06/15/2027", 256),
                Arguments.of(dateQuestion, "The agreement renews on 15 June 2027.",
                        "The agreement renews on 15 June 2027.", 256),
                Arguments.of(dateQuestion, "The agreement renews on June 15, 2027.",
                        "The agreement renews on June 15, 2027.", 256),
                Arguments.of(dateQuestion, "The renewal date is set. It is June 15, 2027.",
                        "The renewal date is set. It is June 15, 2027.", 256),
                Arguments.of("When is the Atlas renewal?", "The Atlas renewal is scheduled. The date is Jun 15, 2027.",
                        "The Atlas renewal is scheduled. The date is Jun 15, 2027.", 256),
                Arguments.of(dateQuestion, "Renewal date: Jun 15, 2027.", "Renewal date: Jun 15, 2027.", 256),
                Arguments.of("When is the Atlas contract renewal date?",
                        "The Atlas contract renewal date is confirmed. The new term starts on May 6, 2027.",
                        "The Atlas contract renewal date is confirmed. The new term starts on May 6, 2027.", 256),
                Arguments.of("Where is the signed contract?", "Signed contract location: filing cabinet.",
                        "Signed contract location: filing cabinet.", 256),
                Arguments.of("What is the contract reference?", "Contract reference: CN-1048.",
                        "Contract reference: CN-1048.", 256),
                Arguments.of("Where is the signed contract?", "The signed contract needs review. "
                        + "The signed contract is in the filing cabinet.", "The signed contract is in the filing cabinet.",
                        256),
                Arguments.of(dateQuestion, withBackground, shortFact, 64),
                Arguments.of(dateQuestion, "Renewal date: May 6, 2027 or June 12, 2027.",
                        "Renewal date: May 6, 2027 or June 12, 2027.", 64),
                Arguments.of(dateQuestion, "The lease renewal date is 08/15/2027.",
                        "The lease renewal date is 08/15/2027.", 256),
                Arguments.of("When is the lease renewal date?", "The lease renewal date is 08/15/2027.",
                        "The lease renewal date is 08/15/2027.", 256),
                Arguments.of(dateQuestion, "The lease renewal date was confirmed. It is August 15, 2027.",
                        "The lease renewal date was confirmed. It is August 15, 2027.", 256),
                Arguments.of("When is the lease renewal date?",
                        "The lease renewal date was confirmed. It is August 15, 2027.",
                        "The lease renewal date was confirmed. It is August 15, 2027.", 256));
    }

    @ParameterizedTest
    @MethodSource("topicMentions")
    void topicMentionsAreInsufficientAtEitherBudget(String query, String text) throws Exception {
        upload(owner, text);
        for (int tokens : List.of(8, 256)) {
            search(projected.getFirst());
            question(query, 8, tokens).andExpect(status().isOk())
                    .andExpect(jsonPath("$.sourceDocumentIds").isEmpty())
                    .andExpect(jsonPath("$.evidenceSufficient").value(false))
                    .andExpect(jsonPath("$.degraded").value(true));
        }
    }

    private static Stream<Arguments> topicMentions() {
        return Stream.of(
                Arguments.of("When is the renewal date?",
                        "The renewal date is still unknown. The next payment is due June 15, 2027."),
                Arguments.of("When is the renewal date?",
                        "The renewal date is set and the next payment is June 15, 2027."),
                Arguments.of("Where is the signed contract?", "The signed contract needs review."),
                Arguments.of("Where is the signed contract?", "Signed contract location: see email from Legal."),
                Arguments.of("When is the Atlas contract signing date?",
                        "The Atlas contract signing date is confirmed. The new term starts on May 6, 2027."),
                Arguments.of("When is the Atlas renewal date?",
                        "The Atlas signing date was confirmed. It is August 15, 2027."),
                Arguments.of(QUESTION, "The Atlas budget is pending. Another project has 500 credits."));
    }

    @Test
    void retrievesTheCompleteBudgetAmountWhenTheIndexedChunkSplitsADigit() throws Exception {
        String fact = "The Atlas budget is 500 credits.";
        String split = "The Atlas budget is 5";
        String prefix = "X".repeat(1600 - split.length() - 2) + ". ";
        assertThat(prefix + split).hasSize(1600);
        var document = upload(owner, prefix + fact);
        assertThat(projected).hasSize(2);
        search(1, projected.getFirst());

        question(QUESTION, 1, 64).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString("[Source " + document.id() + "]\n" + fact)));
    }

    @Test
    void keepsCompleteEvidenceWhenTheBoundarySentenceExceedsTheExcerptLimit() throws Exception {
        var document = upload(owner, TEXT + " The Atlas budget is " + "9".repeat(5_000) + " credits.");
        search(1, projected.getFirst());

        question(QUESTION, 1, 256).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString("[Source " + document.id() + "]\n" + TEXT)))
                .andExpect(jsonPath("$.content").value(not(containsString("999"))));
    }

    @Test
    void sharesOneOutputBudgetAcrossEligiblePassagesAndTheirLabels() throws Exception {
        var first = upload(owner, TEXT);
        var second = upload(owner, "Project Atlas budget is 500 credits according to the approved ledger.");
        int tokens = 64;

        search(projected.getLast());
        question(QUESTION, 8, tokens).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(second.id().toString()));

        search(projected.getFirst(), projected.getLast());
        question(QUESTION, 8, tokens).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds.length()").value(1))
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(first.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString("[Source " + first.id() + "]\n" + TEXT)))
                .andExpect(result -> assertThat(JsonMapper.builder().build().readTree(
                        result.getResponse().getContentAsString()).path("content").asText().length())
                        .isLessThanOrEqualTo(tokens * 4));
    }

    @ParameterizedTest
    @MethodSource("qualifiedAssertions")
    void quotesTheCompleteAssertionOrReturnsTheBudgetError(
            String query, String fact, int smallBudget) throws Exception {
        var document = upload(owner, fact);
        search(projected.getFirst());
        question(query, 8, smallBudget).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("GROUNDED_ANSWER_BUDGET_TOO_SMALL"))
                .andExpect(content().string(not(containsString(document.id().toString()))));

        search(projected.getFirst());
        question(query, 8, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString("[Source " + document.id() + "]\n" + fact)));
    }

    private static Stream<Arguments> qualifiedAssertions() {
        String renewal = "When is the Atlas renewal date?";
        return Stream.of(
                Arguments.of(QUESTION, "The Atlas budget is 500 credits below the approved cap for the expansion"
                        + " after accounting for the estimates that the finance committee approved last quarter.", 64),
                Arguments.of(QUESTION, "The Atlas budget is $500 or $750 depending on headcount across the affected teams"
                        + " according to the staffing figures that the finance committee approved last quarter.", 64),
                Arguments.of(renewal, "The Atlas renewal date is May 6, 2027 or June 12, 2027 depending on"
                        + " whether the parties elect to extend the review period for the affected division.", 64),
                Arguments.of(renewal, "The Atlas renewal date is May 6, 2027 see the schedule for details"
                        + " about the divisions and their business coverage described in the signed agreement".repeat(12)
                        + " as this date applies only to the Canadian subsidiary.", 256));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "The lease renewal date was initially listed as August 15, 2027.",
            "The lease renewal date is August 15, 2027."
    })
    void citesTheExplicitLeaseRenewalCorrection(String earlier) throws Exception {
        String corrected = "Correction: the lease renewal date is September 12, 2027.";
        var document = upload(owner, earlier + " " + corrected);
        search(projected.getFirst());

        question("When is the lease renewal date?").andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(corrected)))
                .andExpect(jsonPath("$.content").value(not(containsString("August 15"))))
                .andExpect(jsonPath("$.content").value(not(containsString("It is unclear which date applies."))));

        upload(owner, "Lease renewal date: 09/12/2027.");
        search(projected.getLast(), projected.getFirst());
        question("When is the lease renewal date?", 8, 64).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(corrected)));
    }

    @Test
    void citesBothConflictingDatesAndDisclosesUncertaintyOrReturnsTheBudgetError() throws Exception {
        String firstDate = "The lease renewal date is August 15, 2027.";
        String secondDate = "The lease renewal date is September 12, 2027.";
        var first = upload(owner, firstDate);
        var second = upload(owner, secondDate);
        String query = "When is the lease renewal date?";

        search(projected.getFirst(), projected.getLast());
        question(query, 8, 256).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(first.id().toString()))
                .andExpect(jsonPath("$.sourceDocumentIds[1]").value(second.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString("It is unclear which date applies.")))
                .andExpect(jsonPath("$.content").value(containsString(firstDate)))
                .andExpect(jsonPath("$.content").value(containsString(secondDate)))
                .andExpect(jsonPath("$.evidenceSufficient").value(false));

        search(projected.getFirst(), projected.getLast());
        question(query, 8, 64).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("GROUNDED_ANSWER_BUDGET_TOO_SMALL"));
    }

    @Test
    void keepsTheSigningDateOutOfTheRenewalComparison() throws Exception {
        upload(owner, "The lease renewal date is August 15, 2027 and the signing date is July 1, 2027.");
        var combined = projected.getLast();
        String agreement = "The lease renewal date is 08/15/2027.";
        var corroborating = upload(owner, agreement);
        search(projected.getLast(), combined);

        question("When is the lease renewal date?", 8, 64).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(corroborating.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(agreement)))
                .andExpect(jsonPath("$.content").value(not(containsString("It is unclear which date applies."))));
    }

    @Test
    void treatsSwappedRegionalAssignmentsAsConflictingEvenWithTheSameDates() throws Exception {
        String firstDates = "The Atlas renewal date is May 6, 2027 for Canada and June 12, 2027 for the US.";
        String secondDates = "The Atlas renewal date is June 12, 2027 for Canada and May 6, 2027 for the US.";
        var first = upload(owner, firstDates);
        var second = upload(owner, secondDates);
        for (String query : List.of("When is the Atlas renewal date?", "When is the Atlas renewal date for Canada?")) {
            search(projected.getFirst(), projected.getLast());
            question(query, 8, 64).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("GROUNDED_ANSWER_BUDGET_TOO_SMALL"));

            search(projected.getFirst(), projected.getLast());
            question(query, 8, 256).andExpect(status().isOk())
                    .andExpect(jsonPath("$.sourceDocumentIds[0]").value(first.id().toString()))
                    .andExpect(jsonPath("$.sourceDocumentIds[1]").value(second.id().toString()))
                    .andExpect(jsonPath("$.content").value(containsString(firstDates)))
                    .andExpect(jsonPath("$.content").value(containsString(secondDates)))
                    .andExpect(jsonPath("$.content").value(containsString("It is unclear which date applies.")));
        }
    }

    @Test
    void recognizesEquivalentNumericAndWrittenDates() throws Exception {
        var numeric = upload(owner, "The lease renewal date is 08/15/2027.");
        var first = projected.getLast();
        var written = upload(owner, "The lease renewal date is August\u168015, 2027.");
        search(first, projected.getLast());

        question("When is the lease renewal date?").andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(numeric.id().toString()))
                .andExpect(jsonPath("$.sourceDocumentIds[1]").value(written.id().toString()))
                .andExpect(jsonPath("$.content").value(not(containsString("It is unclear which date applies."))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsTheLastVerifiedAnswerWithAnyRequiredContext(boolean referringDate) throws Exception {
        var candidates = new ArrayList<DocumentCandidate>();
        for (int i = 0; i < 7; i++) {
            upload(owner, "P".repeat(1598) + ". " + "B".repeat(referringDate ? 2335 : 1598) + ".");
            candidates.add(projected.getLast());
        }
        String query = QUESTION;
        String expected = TEXT;
        String source = TEXT + " " + "Y".repeat(650) + ".";
        if (referringDate) {
            String anchor = "The Atlas renewal date is confirmed.";
            String date = "It is August 15, 2027.";
            expected = anchor + " " + date;
            source = "X".repeat(1600 - anchor.length() - 3) + ". " + expected;
            query = "When is the Atlas renewal date?";
        }
        var answer = upload(owner, source);
        candidates.add(projected.getLast());
        for (var ordered : List.of(candidates, candidates.reversed())) {
            search(ordered.toArray(DocumentCandidate[]::new));
            question(query).andExpect(status().isOk())
                    .andExpect(jsonPath("$.sourceDocumentIds[0]").value(answer.id().toString()))
                    .andExpect(jsonPath("$.content").value(containsString(expected)));
        }
    }

    @Test
    void acceptsAnAmountAtActualEofButDiscardsTheSameTextAtAnExtractionCutoff() throws Exception {
        String fact = "The Atlas budget is $500";
        String prefix = "X".repeat(65_536 - fact.length() - 2) + ". " + fact;
        var complete = upload(owner, prefix);
        var completeChunk = projected.getLast();
        assertThat(completeChunk.getDocumentId()).isEqualTo(complete.id().toString());
        var truncated = upload(owner, prefix + "0.");
        var truncatedChunk = projected.getLast();
        assertThat(truncatedChunk.getDocumentId()).isEqualTo(truncated.id().toString());

        search(truncatedChunk);
        question(QUESTION).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds").isEmpty())
                .andExpect(jsonPath("$.degraded").value(true));

        search(completeChunk);
        question(QUESTION).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(complete.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(fact)));
    }

    @Test
    void keepsTheReferringSentenceWithItsTopicAcrossAdjacentCoordinates() throws Exception {
        String anchor = "The Atlas renewal is scheduled.";
        String continuation = "The date is Jun 15, 2027.";
        String prefix = "X".repeat(1600 - anchor.length() - 3) + ". " + anchor + " ";
        var document = upload(owner, prefix + continuation);
        assertThat(projected).hasSize(2);
        search(projected.getFirst(), projected.getLast());

        question("When is the Atlas renewal?").andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(anchor + " " + continuation)));
    }

    @Test
    void keepsAQualifierBeforeTheOnlyRequestedChunk() throws Exception {
        String qualifier = "Do not assume ";
        upload(owner, "X".repeat(1600 - qualifier.length() - 2) + ". " + qualifier + "the Atlas budget is $500.");
        assertThat(projected).hasSize(2);
        search(1, projected.getLast());

        question(QUESTION, 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds").isEmpty())
                .andExpect(jsonPath("$.evidenceSufficient").value(false))
                .andExpect(jsonPath("$.degraded").value(true));
    }

    @Test
    void deduplicatesTheSamePassageBeforeChargingTheResponseBudget() throws Exception {
        String fact = "The Atlas budget is 500 credits.";
        String prefix = "X".repeat(1600 - "The Atlas budget is 5".length() - 2) + ". ";
        var first = upload(owner, prefix + fact);
        var firstChunk = projected.getFirst();
        var overlappingChunk = projected.getLast();
        assertThat(projected).hasSize(2);
        String ledger = "Atlas ledger budget: 500 credits.";
        var second = upload(owner, ledger);
        search(firstChunk, overlappingChunk, projected.getLast());

        question(QUESTION, 8, 80).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds.length()").value(2))
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(first.id().toString()))
                .andExpect(jsonPath("$.sourceDocumentIds[1]").value(second.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(ledger)))
                .andExpect(result -> {
                    String answer = JsonMapper.builder().build().readTree(result.getResponse().getContentAsString())
                            .path("content").asText();
                    assertThat(answer.indexOf(fact)).isEqualTo(answer.lastIndexOf(fact));
                    assertThat(answer).hasSizeLessThanOrEqualTo(80 * 4);
                });
    }

    @Test
    void retainsDistinctPassagesFromTheSameSource() throws Exception {
        String ledger = "Atlas ledger budget: 500 credits.";
        var document = upload(owner, TEXT + " " + "X".repeat(1600) + ". " + ledger);
        search(projected.getFirst(), projected.getLast());

        question(QUESTION, 8, 256).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds.length()").value(1))
                .andExpect(jsonPath("$.sourceDocumentIds[0]").value(document.id().toString()))
                .andExpect(jsonPath("$.content").value(containsString(TEXT)))
                .andExpect(jsonPath("$.content").value(containsString(ledger)));
    }

    @Test
    void returnsRankedEvidenceThatFitsTheSourceReadBudget() throws Exception {
        byte[] healthy = new byte[9 * 1024 * 1024];
        Arrays.fill(healthy, (byte) ' ');
        // The next sentence verifies the fact's boundary inside the bounded text projection.
        byte[] fact = (TEXT + " Attachment follows.").getBytes(StandardCharsets.UTF_8);
        System.arraycopy(fact, 0, healthy, 0, fact.length);
        UUID[] expected = new UUID[7];
        for (int i = 0; i < 8; i++) {
            var document = upload(owner, healthy);
            if (i < expected.length) {
                expected[i] = document.id();
            }
        }

        var last = projected.getLast();
        var candidates = new ArrayList<>(projected);
        // A version mismatch for the last source must not give it priority over a current source.
        candidates.addFirst(last.toBuilder().setIndexedVersion(1).build());
        search(9, candidates.toArray(DocumentCandidate[]::new));
        question(QUESTION, 9).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds.length()").value(expected.length))
                .andExpect(result -> {
                    var sourceIds = JsonMapper.builder().build().readTree(result.getResponse().getContentAsString())
                            .path("sourceDocumentIds");
                    assertThat(sourceIds).extracting(node -> UUID.fromString(node.asText())).containsExactly(expected);
                });
    }

    @Test
    void omitsADeletedSourceEvenWhenItsObjectAndVectorStillExist() throws Exception {
        var document = upload(owner, TEXT);
        AtomicInteger reads = new AtomicInteger();
        doAnswer(ignored -> {
            if (reads.incrementAndGet() == 2) {
                documents.deleteById(document.id());
            }
            return null;
        }).when(vaultAccess).authorize(eq(owner), eq("document:read"), any());

        search(projected.getFirst());
        question(QUESTION).andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceDocumentIds").isEmpty())
                .andExpect(content().string(not(containsString(TEXT))))
                .andExpect(content().string(not(containsString(document.id().toString()))));
        assertThat(reads).hasValue(2);
        assertThat(documents.existsById(document.id())).isFalse();
    }

    @Test
    void refusesUnrequestedCoordinatesInAnOtherwiseValidEvidenceReply() throws Exception {
        upload(owner, TEXT);
        var requested = projected.getFirst();
        var unrequested = requested.toBuilder().setDocumentId(UUID.randomUUID().toString()).build();
        channel.shutdownNow();
        server.shutdownNow();
        var substituted = new DocumentRetrievalServiceGrpc.DocumentRetrievalServiceImplBase() {
            @Override
            public void resolveCandidates(ResolveCandidatesRequest request,
                    StreamObserver<ResolveCandidatesResponse> reply) {
                assertThat(request.getCandidatesList()).containsExactly(requested);
                reply.onNext(ResolveCandidatesResponse.newBuilder()
                        .addExcerpts(VerifiedDocumentExcerpt.newBuilder().setSource(unrequested).setText(TEXT))
                        .build());
                reply.onCompleted();
            }
        };
        startEvidenceServer(substituted.bindService());

        search(requested);
        expectUnavailable(question(QUESTION))
                .andExpect(content().string(not(containsString(unrequested.getDocumentId()))));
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
        String content = (TEXT + " ").repeat(1_756);
        upload(owner, content);
        var candidates = projected.stream().limit(32).toArray(DocumentCandidate[]::new);
        assertThat(candidates).hasSize(32);
        long[] times = new long[30];
        for (int i = -10; i < times.length; i++) {
            search(32, candidates);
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
        search(8, candidates);
    }

    private void search(int limit, DocumentCandidate... candidates) {
        String points = Arrays.stream(candidates).map(candidate -> """
                {"payload":{"document_id":"%s","chunk_id":"%s","document_version":%d,"snippet":"fabricated vector text"}}
                """.formatted(candidate.getDocumentId(), candidate.getChunkId(), candidate.getIndexedVersion()))
                .collect(Collectors.joining(","));
        qdrant.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.filter.must[0].match.value").value(owner.accountId().toString()))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.filter.must[1].match.value").value(owner.tenantId()))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath("$.limit").value(limit))
                .andRespond(withSuccess("{\"result\":[" + points + "]}", MediaType.APPLICATION_JSON));
    }

    private ResultActions question(String query) throws Exception {
        return question(query, 8);
    }

    private ResultActions question(String query, int limit) throws Exception {
        return question(query, limit, null);
    }

    private ResultActions question(String query, int limit, Integer outputTokens) throws Exception {
        var body = JsonMapper.builder().build().createObjectNode().put("query", query).put("maxSources", limit);
        if (outputTokens != null) {
            body.put("maxOutputTokens", outputTokens);
        }
        var span = tracer.nextSpan().name("grounding.integration.request").start();
        expectedTrace = span.context().traceId();
        try (var scope = tracer.withSpan(span)) {
            var response = http.perform(post("/api/v1/assistant/grounded-questions")
                    .header(HttpHeaders.AUTHORIZATION, BEARER)
                    .header("X-Correlation-ID", correlation.toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body.toString()));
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

    private ResultActions expectUnavailable(ResultActions response) throws Exception {
        return response.andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("GROUNDED_ANSWER_UNAVAILABLE"))
                .andExpect(jsonPath("$.retryable").value(true))
                .andExpect(content().string(not(containsString(TEXT))));
    }

    private DocumentView upload(DocumentVaultSubject subject, String text) {
        return upload(subject, text.getBytes(StandardCharsets.UTF_8));
    }

    private DocumentView upload(DocumentVaultSubject subject, byte[] contents) {
        expectProjection(true);
        var result = vault.upload(subject, new ByteArrayInputStream(contents),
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
