package com.lifeos.gateway.graphql;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.lifeos.gateway.graphql.DashboardAggregationService.Observed;
import com.lifeos.gateway.observability.CorrelationIdSupport;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/** Transitional owner-scoped REST reads. The source deadline covers headers and streamed bodies. */
@Component
class DashboardRestClient implements AutoCloseable {

    private static final int MAX_SOURCE_ROWS = 100;
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;

    private final HttpClient client;
    private final ObjectReader reader;
    private final URI tasks;
    private final URI calendar;
    private final URI budgets;
    private final URI transactions;

    @Autowired
    DashboardRestClient(
            ObjectMapper mapper,
            @Value("${gateway.dashboard.task-upstream:http://localhost:8082}") URI taskUpstream,
            @Value("${gateway.dashboard.calendar-upstream:http://localhost:8085}") URI calendarUpstream,
            @Value("${gateway.dashboard.finance-upstream:http://localhost:8086}") URI financeUpstream) {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500))
                .followRedirects(HttpClient.Redirect.NEVER).build(), mapper, taskUpstream, calendarUpstream, financeUpstream);
    }

    DashboardRestClient(HttpClient client, ObjectMapper mapper, URI taskUpstream, URI calendarUpstream, URI financeUpstream) {
        this.client = client;
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.tasks = taskUpstream.resolve("/api/v1/tasks");
        this.calendar = calendarUpstream.resolve("/api/v1/calendar/events?limit=" + MAX_SOURCE_ROWS);
        this.budgets = financeUpstream.resolve("/api/v1/finance/budgets?page=0&size=" + MAX_SOURCE_ROWS);
        this.transactions = financeUpstream.resolve("/api/v1/finance/transactions?page=0&size=" + MAX_SOURCE_ROWS);
    }

    Observed<DashboardSnapshot.TaskMetrics> tasks(String authorization, String correlationId, long deadline)
            throws Exception {
        JsonNode rows = rows(tasks, authorization, correlationId, deadline);
        int count = count(rows);
        int active = 0;
        int completed = 0;
        for (int index = 0; index < count; index++) {
            JsonNode status = rows.get(index).path("status");
            if (!status.isTextual() || status.textValue().isBlank()) {
                throw new IOException("Invalid dashboard source response");
            }
            if ("ACTIVE".equalsIgnoreCase(status.textValue())) {
                active++;
            }
            if ("COMPLETED".equalsIgnoreCase(status.textValue())) {
                completed++;
            }
        }
        return new Observed<>(new DashboardSnapshot.TaskMetrics(count, active, completed), null);
    }

    Observed<DashboardSnapshot.CalendarMetrics> calendar(String authorization, String correlationId, long deadline)
            throws Exception {
        int count = count(rows(calendar, authorization, correlationId, deadline));
        return new Observed<>(new DashboardSnapshot.CalendarMetrics(count, "AVAILABLE"), null);
    }

    Observed<DashboardSnapshot.FinanceMetrics> finance(String authorization, String correlationId, long deadline)
            throws Exception {
        int budgetCount = count(rows(budgets, authorization, correlationId, deadline));
        int transactionCount = count(rows(transactions, authorization, correlationId, deadline));
        return new Observed<>(new DashboardSnapshot.FinanceMetrics(budgetCount, transactionCount, "AVAILABLE"), null);
    }

    private JsonNode rows(URI uri, String authorization, String correlationId, long deadline) throws Exception {
        var request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofNanos(DashboardAggregationService.remainingNanos(deadline)))
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .header(HttpHeaders.ACCEPT, "application/json");
        if (correlationId != null) {
            request.header(CorrelationIdSupport.HEADER_NAME, correlationId);
        }
        W3CTraceContextPropagator.getInstance().inject(Context.current(), request, HttpRequest.Builder::setHeader);
        var pending = client.sendAsync(request.GET().build(),
                HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_RESPONSE_BYTES));
        try {
            var response = pending.get(DashboardAggregationService.remainingNanos(deadline), TimeUnit.NANOSECONDS);
            if (response.statusCode() != 200) {
                throw new IOException("Dashboard source rejected the read");
            }
            JsonNode body = reader.readTree(response.body());
            JsonNode rows = body.isArray() ? body : body.path("content");
            if (!rows.isArray()) {
                throw new IOException("Invalid dashboard source response");
            }
            return rows;
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof HttpTimeoutException timeout) {
                throw timeout;
            }
            throw new IOException("Dashboard source read failed");
        } finally {
            pending.cancel(true);
        }
    }

    private static int count(JsonNode rows) throws IOException {
        int count = Math.min(MAX_SOURCE_ROWS, rows.size());
        for (int index = 0; index < count; index++) {
            if (!rows.get(index).isObject()) {
                throw new IOException("Invalid dashboard source row");
            }
        }
        return count;
    }

    @Override
    public void close() {
        client.shutdownNow();
    }
}
