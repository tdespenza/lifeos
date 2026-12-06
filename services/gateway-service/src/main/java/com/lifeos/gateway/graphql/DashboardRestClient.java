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
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/** Transitional owner-scoped REST reads. The source deadline covers headers and streamed bodies. */
@Component
class DashboardRestClient {

    private static final int MAX_SOURCE_ROWS = 100;
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;

    private final HttpClient client;
    private final ObjectReader reader;
    private final URI tasks;
    private final URI calendar;
    private final URI budgets;
    private final URI transactions;

    DashboardRestClient(
            @Qualifier("dashboardHttpClient") HttpClient client,
            ObjectMapper mapper,
            @Value("${gateway.dashboard.task-upstream:http://localhost:8082}") URI taskUpstream,
            @Value("${gateway.dashboard.calendar-upstream:http://localhost:8085}") URI calendarUpstream,
            @Value("${gateway.dashboard.finance-upstream:http://localhost:8086}") URI financeUpstream) {
        this.client = client;
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.tasks = taskUpstream.resolve("/api/v1/tasks/dashboard");
        this.calendar = calendarUpstream.resolve("/api/v1/calendar/events/dashboard");
        this.budgets = financeUpstream.resolve("/api/v1/finance/budgets?page=0&pageSize=" + MAX_SOURCE_ROWS);
        this.transactions = financeUpstream.resolve("/api/v1/finance/transactions?page=0&pageSize=" + MAX_SOURCE_ROWS);
    }

    Observed<DashboardSnapshot.TaskMetrics> tasks(String authorization, String correlationId, long deadline)
            throws Exception {
        var metrics = read(tasks, authorization, correlationId, deadline);
        return new Observed<>(new DashboardSnapshot.TaskMetrics(
                countField(metrics, "total"), countField(metrics, "active"), countField(metrics, "completed")), null);
    }

    Observed<DashboardSnapshot.CalendarMetrics> calendar(String authorization, String correlationId, long deadline)
            throws Exception {
        int count = countField(read(calendar, authorization, correlationId, deadline), "eventCount");
        return new Observed<>(new DashboardSnapshot.CalendarMetrics(count, "AVAILABLE"), null);
    }

    Observed<DashboardSnapshot.FinanceMetrics> finance(String authorization, String correlationId, long deadline)
            throws Exception {
        int budgetCount = count(read(budgets, authorization, correlationId, deadline).path("items"));
        DashboardAggregationService.remainingNanos(deadline);
        try {
            int transactionCount = count(read(transactions, authorization, correlationId, deadline).path("items"));
            DashboardAggregationService.remainingNanos(deadline);
            return new Observed<>(new DashboardSnapshot.FinanceMetrics(budgetCount, transactionCount, "AVAILABLE"), null);
        } catch (IOException | InterruptedException | TimeoutException exception) {
            return new Observed<>(new DashboardSnapshot.FinanceMetrics(budgetCount, 0, "PARTIAL"), null, exception);
        }
    }

    private static int countField(JsonNode body, String field) throws IOException {
        JsonNode count = body.path(field);
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() < 0
                || count.intValue() > MAX_SOURCE_ROWS) {
            throw new IOException("Invalid dashboard source count");
        }
        return count.intValue();
    }

    private JsonNode read(URI uri, String authorization, String correlationId, long deadline)
            throws IOException, InterruptedException, TimeoutException {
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
            return reader.readTree(response.body());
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
        if (!rows.isArray()) {
            throw new IOException("Invalid dashboard source response");
        }
        int count = Math.min(MAX_SOURCE_ROWS, rows.size());
        for (int index = 0; index < count; index++) {
            if (!rows.get(index).isObject()) {
                throw new IOException("Invalid dashboard source row");
            }
        }
        return count;
    }
}
