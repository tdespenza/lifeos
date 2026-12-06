package com.lifeos.calendar.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lifeos.calendar.authorization.CalendarAccessService;
import com.lifeos.calendar.authorization.CalendarAuthorizationActions;
import com.lifeos.calendar.authorization.CalendarAuthorizationDenied;
import com.lifeos.calendar.authorization.CalendarSubject;
import com.lifeos.calendar.domain.CalendarEvent;
import com.lifeos.calendar.domain.CalendarEventReminderRepository;
import com.lifeos.calendar.domain.CalendarEventRepository;
import com.lifeos.calendar.domain.CalendarMutationIdempotencyRepository;
import com.lifeos.calendar.domain.CalendarOccurrenceRepository;
import com.lifeos.calendar.domain.CalendarOutboxDeadLetterRepository;
import com.lifeos.calendar.domain.CalendarOutboxEventRepository;
import com.lifeos.calendar.domain.CalendarReminderRepository;
import com.lifeos.calendar.domain.CalendarScheduleLockRepository;
import com.lifeos.calendar.domain.CalendarSecurityAuditEventRepository;
import com.lifeos.calendar.domain.CalendarTimeBlockRepository;
import com.lifeos.calendar.grpc.CalendarMetricsGrpcService;
import com.lifeos.grpc.v1.CalendarMetrics;
import com.lifeos.grpc.v1.DashboardCaller;
import com.lifeos.grpc.v1.ScopedDashboardRequest;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Executable public contract for ETag/idempotency and safe unsupported Task/Goal links. */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CalendarControllerContractTest {

    private static final String ACCESS_TOKEN_PROOF =
            "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CalendarOutboxEventRepository outboxRepository;

    @Autowired
    private CalendarOutboxDeadLetterRepository deadLetterRepository;

    @Autowired
    private CalendarReminderRepository reminderRepository;

    @Autowired
    private CalendarOccurrenceRepository occurrenceRepository;

    @Autowired
    private CalendarEventReminderRepository eventReminderRepository;

    @Autowired
    private CalendarEventRepository eventRepository;

    @Autowired
    private CalendarTimeBlockRepository timeBlockRepository;

    @Autowired
    private CalendarScheduleLockRepository scheduleLockRepository;

    @Autowired
    private CalendarMutationIdempotencyRepository idempotencyRepository;

    @Autowired
    private CalendarSecurityAuditEventRepository auditRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private CalendarMetricsGrpcService metricsService;

    @MockitoBean
    private CalendarAccessService accessService;

    private CalendarSubject subject;

    @BeforeEach
    void setUp() {
        deadLetterRepository.deleteAll();
        outboxRepository.deleteAll();
        reminderRepository.deleteAll();
        occurrenceRepository.deleteAll();
        eventReminderRepository.deleteAll();
        eventRepository.deleteAll();
        timeBlockRepository.deleteAll();
        scheduleLockRepository.deleteAll();
        idempotencyRepository.deleteAll();
        auditRepository.deleteAll();
        subject = new CalendarSubject(UUID.randomUUID(), UUID.randomUUID(), "password", ACCESS_TOKEN_PROOF);
        when(accessService.authenticate("Bearer calendar-contract-token")).thenReturn(subject);
        // The interaction is verified by the service/integration suite; this boundary test models an Identity allow.
        org.mockito.Mockito.doNothing().when(accessService).authorize(any(), any(), any());
    }

    @Test
    void dashboardCountFitsEvenWhenTheRichEventPageExceedsTheGatewayBodyCap() throws Exception {
        var start = Instant.parse("2026-08-17T16:00:00Z");
        // Backslashes are valid description text and exercise JSON escaping at the HTTP boundary.
        var description = "\\".repeat(3000);
        eventRepository.saveAllAndFlush(IntStream.range(0, 101)
                .mapToObj(index -> CalendarEvent.active(UUID.randomUUID(), subject.accountId(), subject.tenantId(),
                        "Event " + index, description, start.plusSeconds(index), start.plusSeconds(index + 60),
                        "UTC", null, UUID.randomUUID(), start))
                .toList());

        var rich = mockMvc.perform(get("/api/v1/calendar/events").param("limit", "100")
                        .header("Authorization", "Bearer calendar-contract-token"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(rich.getResponse().getContentAsByteArray()).hasSizeGreaterThan(512 * 1024);

        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        var count = mockMvc.perform(get("/api/v1/calendar/events/dashboard")
                        .header("Authorization", "Bearer calendar-contract-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventCount").value(100))
                .andExpect(jsonPath("$.atLimit").value(true))
                .andReturn();
        assertThat(count.getResponse().getContentAsByteArray()).hasSizeLessThan(100);
        assertThat(statistics.getEntityLoadCount()).isZero();
        assertThat(statistics.getQueries()).singleElement().satisfies(query ->
                assertThat(statistics.getQueryStatistics(query).getExecutionRowCount()).isEqualTo(100));

        var grpc = ArgumentCaptor.forClass(CalendarMetrics.class);
        verify(readGrpcMetrics()).onNext(grpc.capture());
        assertThat(grpc.getValue().getEventCount()).isEqualTo(100);
        assertThat(grpc.getValue().getAtLimit()).isTrue();
    }

    @Test
    void dashboardCountsOnlyOwnedEventsInThePersonalTenantOnEitherTransport() throws Exception {
        eventRepository.saveAllAndFlush(List.of(
                event(subject.accountId(), subject.tenantId()),
                event(UUID.randomUUID(), subject.tenantId()),
                event(subject.accountId(), UUID.randomUUID().toString())));
        mockMvc.perform(get("/api/v1/calendar/events/dashboard")
                        .header("Authorization", "Bearer calendar-contract-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventCount").value(1))
                .andExpect(jsonPath("$.atLimit").value(false));
        var grpc = ArgumentCaptor.forClass(CalendarMetrics.class);
        verify(readGrpcMetrics()).onNext(grpc.capture());
        assertThat(grpc.getValue().getEventCount()).isEqualTo(1);
        assertThat(grpc.getValue().getAtLimit()).isFalse();
    }

    @Test
    void dashboardRequiresTheEventListDecisionOnEitherTransport() throws Exception {
        doThrow(new CalendarAuthorizationDenied()).when(accessService)
                .authorize(eq(subject), eq(CalendarAuthorizationActions.EVENT_LIST), any());

        mockMvc.perform(get("/api/v1/calendar/events/dashboard")
                        .header("Authorization", "Bearer calendar-contract-token"))
                .andExpect(status().isForbidden());
        var response = readGrpcMetrics();
        verify(response).onError(argThat(error -> Status.fromThrowable(error).getCode() == Status.Code.PERMISSION_DENIED));
        verify(response, never()).onNext(any());
    }

    private static CalendarEvent event(UUID owner, String tenant) {
        var start = Instant.parse("2026-08-17T16:00:00Z");
        return CalendarEvent.active(UUID.randomUUID(), owner, tenant, "Event", null, start, start.plusSeconds(60),
                "UTC", null, UUID.randomUUID(), start);
    }

    @Test
    void createsAndReplaysAnEventWithETagAndLocation() throws Exception {
        String body = """
                {"title":"Planning session","description":null,"startAt":"2026-08-17T16:00:00Z","endAt":"2026-08-17T17:00:00Z","timeZone":"America/Chicago","recurrence":null,"reminders":[]}
                """;

        mockMvc.perform(post("/api/v1/calendar/events")
                        .header("Authorization", "Bearer calendar-contract-token")
                        .header("Idempotency-Key", "calendar-controller-retry-0001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"0\""))
                .andExpect(header().string("Location", org.hamcrest.Matchers.containsString("/api/v1/calendar/events/")))
                .andExpect(jsonPath("$.title").value("Planning session"));

        mockMvc.perform(post("/api/v1/calendar/events")
                        .header("Authorization", "Bearer calendar-contract-token")
                        .header("Idempotency-Key", "calendar-controller-retry-0001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andExpect(jsonPath("$.title").value("Planning session"));
    }

    @Test
    void rejectsTaskLinksUntilTheTaskGoalAuthorizationProjectionExists() throws Exception {
        String body = """
                {"linkType":"GOAL","linkedResourceId":"%s","startAt":"2026-08-17T18:00:00Z","endAt":"2026-08-17T19:00:00Z","timeZone":"America/Chicago"}
                """.formatted(UUID.randomUUID());

        mockMvc.perform(post("/api/v1/calendar/time-blocks")
                        .header("Authorization", "Bearer calendar-contract-token")
                        .header("Idempotency-Key", "calendar-goal-link-rejected")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Task and Goal")));
    }
    @SuppressWarnings("unchecked")
    private StreamObserver<CalendarMetrics> readGrpcMetrics() {
        StreamObserver<CalendarMetrics> response = mock(StreamObserver.class);
        var request = ScopedDashboardRequest.newBuilder().setAccountId(subject.accountId().toString())
                .setTenantId(subject.tenantId()).setPeriodDays(30).build();
        var caller = new DashboardCaller(subject.sessionId(), subject.authenticationMethod(), subject.accessTokenProof());
        Context.current().withValue(DashboardCaller.CONTEXT, caller)
                .run(() -> metricsService.getMetrics(request, response));
        return response;
    }

}
