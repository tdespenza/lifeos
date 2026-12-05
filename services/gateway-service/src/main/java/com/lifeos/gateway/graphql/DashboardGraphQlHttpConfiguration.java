package com.lifeos.gateway.graphql;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import graphql.ExecutionInput;
import graphql.ExecutionResultImpl;
import jakarta.servlet.ServletException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.graphql.MediaTypes;
import org.springframework.graphql.server.WebGraphQlHandler;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.server.support.SerializableGraphQlRequest;
import org.springframework.graphql.server.webmvc.GraphQlHttpHandler;
import org.springframework.graphql.server.webmvc.GraphQlSseHandler;
import org.springframework.graphql.support.DefaultExecutionGraphQlResponse;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractHttpMessageConverter;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;
import reactor.core.publisher.Mono;

/** Reuses Boot's GraphQL route and execution service with bounded HTTP document conversion. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class DashboardGraphQlHttpConfiguration {

    private static final int MAX_BYTES = 64 * 1024;
    private static final int MAX_BUFFERS = 64;
    private static final String DASHBOARD_V1 = "DashboardV1";

    @Bean
    GraphQlHttpHandler graphQlHttpHandler(WebGraphQlHandler handler, ObjectMapper mapper) throws IOException {
        String document = new ClassPathResource("graphql-operations/dashboard-v1.graphql")
                .getContentAsString(StandardCharsets.UTF_8);
        return new GraphQlHttpHandler(handler, new BoundedConverter(mapper, document)) {
            @Override
            public ServerResponse handleRequest(ServerRequest request) throws ServletException {
                try {
                    return super.handleRequest(request);
                } catch (RequestRejected exception) {
                    return prepareResponse(request, Mono.just(new RejectedResponse(exception)));
                }
            }

            @Override
            protected HttpStatus selectResponseStatus(WebGraphQlResponse response, MediaType mediaType) {
                return response instanceof RejectedResponse rejection ? rejection.status
                        : super.selectResponseStatus(response, mediaType);
            }
        };
    }

    @Bean
    GraphQlSseHandler graphQlSseHandler(WebGraphQlHandler handler) {
        return new GraphQlSseHandler(handler) {
            @Override
            public ServerResponse handleRequest(ServerRequest request) {
                return ServerResponse.status(HttpStatus.NOT_ACCEPTABLE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(error("GraphQL requires a JSON response"));
            }
        };
    }

    private static Map<String, Object> error(String message) {
        return Map.of("errors", List.of(Map.of("message", message)));
    }

    private static final class BoundedConverter extends AbstractHttpMessageConverter<Object> {

        private static final MediaType RAW_GRAPHQL = MediaType.parseMediaType("application/graphql");
        private final ObjectMapper mapper;
        private final String dashboardV1;
        private final Semaphore requestBuffers = new Semaphore(MAX_BUFFERS);
        private final Semaphore responseBuffers = new Semaphore(MAX_BUFFERS);

        BoundedConverter(ObjectMapper mapper, String dashboardV1) {
            super(MediaType.APPLICATION_JSON, MediaTypes.APPLICATION_GRAPHQL_RESPONSE,
                    MediaType.parseMediaType("application/graphql+json"), RAW_GRAPHQL);
            this.mapper = mapper;
            this.dashboardV1 = dashboardV1;
        }

        @Override
        protected boolean supports(Class<?> type) {
            return SerializableGraphQlRequest.class == type || Map.class.isAssignableFrom(type);
        }

        @Override
        protected Object readInternal(Class<?> type, HttpInputMessage input) {
            if (input.getHeaders().getContentLength() > MAX_BYTES) {
                throw requestTooLarge();
            }
            if (!requestBuffers.tryAcquire()) {
                throw new RequestRejected(HttpStatus.SERVICE_UNAVAILABLE, DashboardGraphQlError.REQUEST_CAPACITY_EXCEEDED);
            }
            try {
                byte[] bytes = input.getBody().readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) {
                    throw requestTooLarge();
                }
                if (RAW_GRAPHQL.includes(input.getHeaders().getContentType())) {
                    var request = new SerializableGraphQlRequest();
                    request.setQuery(new String(bytes, StandardCharsets.UTF_8));
                    return request;
                }
                JsonNode body = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
                if (body == null || !body.isObject()) {
                    throw invalidRequest();
                }
                return request(body);
            } catch (IOException | IllegalArgumentException exception) {
                throw invalidRequest();
            } finally {
                requestBuffers.release();
            }
        }

        private SerializableGraphQlRequest request(JsonNode body) {
            String query = text(body, "query");
            String name = text(body, "operationName");
            if (body.has("operationId")) {
                if (!DASHBOARD_V1.equals(text(body, "operationId"))
                        || body.has("query") || (name != null && !DASHBOARD_V1.equals(name))) {
                    throw new RequestRejected(HttpStatus.BAD_REQUEST, DashboardGraphQlError.INVALID_OPERATION);
                }
                query = dashboardV1;
                name = DASHBOARD_V1;
            }
            if (query == null || query.isBlank()) {
                throw invalidRequest();
            }
            var request = new SerializableGraphQlRequest();
            request.setQuery(query);
            request.setOperationName(name);
            request.setVariables(object(body, "variables"));
            request.setExtensions(object(body, "extensions"));
            return request;
        }

        private static String text(JsonNode body, String name) {
            JsonNode value = body.get(name);
            if (value == null || value.isNull()) {
                return null;
            }
            if (!value.isTextual()) {
                throw invalidRequest();
            }
            return value.textValue();
        }

        private Map<String, Object> object(JsonNode body, String name) {
            JsonNode value = body.get(name);
            if (value == null || value.isNull()) {
                return Map.of();
            }
            if (!value.isObject()) {
                throw invalidRequest();
            }
            return mapper.convertValue(value, new TypeReference<Map<String, Object>>() {});
        }

        @Override
        protected void writeInternal(Object value, HttpOutputMessage output) throws IOException {
            if (!responseBuffers.tryAcquire()) {
                mapper.writeValue(output.getBody(), error("GraphQL response capacity exceeded"));
                return;
            }
            try {
                var bytes = new ByteArrayOutputStream();
                try {
                    mapper.writeValue(new LimitedOutput(bytes), value);
                } catch (IOException exception) {
                    // Serialization targets only the private buffer. No response bytes are committed.
                    mapper.writeValue(output.getBody(), error("GraphQL response could not be produced within its limit"));
                    return;
                }
                output.getHeaders().setContentLength(bytes.size());
                bytes.writeTo(output.getBody());
            } finally {
                responseBuffers.release();
            }
        }
    }

    private static RequestRejected invalidRequest() {
        return new RequestRejected(HttpStatus.BAD_REQUEST, DashboardGraphQlError.INVALID_REQUEST);
    }

    private static RequestRejected requestTooLarge() {
        return new RequestRejected(HttpStatus.PAYLOAD_TOO_LARGE, DashboardGraphQlError.REQUEST_TOO_LARGE);
    }

    private static final class RejectedResponse extends WebGraphQlResponse {

        private final HttpStatus status;

        RejectedResponse(RequestRejected rejection) {
            super(new DefaultExecutionGraphQlResponse(ExecutionInput.newExecutionInput().query("").build(),
                    new ExecutionResultImpl(rejection.error.asError())));
            this.status = rejection.status;
        }
    }

    private static final class RequestRejected extends RuntimeException {

        private final HttpStatus status;

        private final DashboardGraphQlError error;

        RequestRejected(HttpStatus status, DashboardGraphQlError error) {
            this.status = status;
            this.error = error;
        }
    }

    private static final class LimitedOutput extends FilterOutputStream {

        private int remaining = MAX_BYTES;

        LimitedOutput(OutputStream output) {
            super(output);
        }

        @Override
        public void write(int value) throws IOException {
            reserve(1);
            out.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            reserve(length);
            out.write(bytes, offset, length);
        }

        private void reserve(int length) throws IOException {
            if (length > remaining) {
                throw new IOException("GraphQL response size limit exceeded");
            }
            remaining -= length;
        }
    }
}
