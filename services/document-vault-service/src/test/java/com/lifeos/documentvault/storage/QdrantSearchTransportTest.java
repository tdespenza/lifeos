package com.lifeos.documentvault.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lifeos.documentvault.config.QdrantDocumentProperties;
import com.lifeos.documentvault.service.DocumentVaultMetrics;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class QdrantSearchTransportTest {

    private static final int RESPONSE_CAP = 2_048;
    private static final int CHUNK_SIZE = 256;
    private static final UUID OWNER = new UUID(0, 1);

    @Test
    void springCleanupStopsOversizedAndErrorBodiesAndAllowsAnotherSearch() {
        var oversized = new ResponseBody(200, " ".repeat(1_048_576));
        var proxyError = new ResponseBody(502, " ".repeat(1_048_576));
        var atLimit = new ResponseBody(200, "{\"result\":[]}" + " ".repeat(RESPONSE_CAP - 13));
        var responses = Stream.concat(Stream.of(oversized, proxyError),
                Stream.concat(Stream.generate(() -> new ResponseBody(502, "proxy error")).limit(30),
                        Stream.of(atLimit))).iterator();
        var client = mock(HttpClient.class);
        when(client.sendAsync(any(), ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any()))
                .thenAnswer(call -> responses.next().respond(call.getArgument(1)));
        var properties = new QdrantDocumentProperties();
        properties.setEnabled(true);
        properties.setMaxSearchCandidates(1);
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(properties.getTimeout());
        var restClient = RestClient.builder().baseUrl("https://qdrant.test").requestFactory(factory).build();
        var index = new QdrantDocumentIndex(restClient, properties, mock(DocumentVaultMetrics.class));

        // Repeat through the admission capacity so an unreleased permit breaks the final request.
        for (int attempt = 0; attempt < 32; attempt++) {
            assertThat(index.search(OWNER, "personal:" + OWNER, "needle").status())
                    .isEqualTo(QdrantDocumentIndex.Status.UNAVAILABLE);
        }
        assertThat(oversized.cancelled).isTrue();
        assertThat(oversized.delivered).isBetween(RESPONSE_CAP + 1, RESPONSE_CAP + 2 * CHUNK_SIZE);
        assertThat(proxyError.cancelled).isTrue();
        assertThat(proxyError.delivered).isLessThanOrEqualTo(CHUNK_SIZE);
        assertThat(index.search(OWNER, "personal:" + OWNER, "needle").status())
                .isEqualTo(QdrantDocumentIndex.Status.AVAILABLE);
        assertThat(atLimit.delivered).isEqualTo(RESPONSE_CAP);
    }

    /** Supplies data on demand to the real JDK body subscriber used by Spring's request factory. */
    private static final class ResponseBody {
        private final int status;
        private final byte[] bytes;
        private int delivered;
        private boolean cancelled;

        private ResponseBody(int status, String body) {
            this.status = status;
            this.bytes = body.getBytes(StandardCharsets.UTF_8);
        }

        @SuppressWarnings("unchecked")
        private CompletableFuture<HttpResponse<InputStream>> respond(
                HttpResponse.BodyHandler<InputStream> handler) {
            var headers = java.net.http.HttpHeaders.of(Map.of(), (name, value) -> true);
            var info = mock(HttpResponse.ResponseInfo.class);
            when(info.statusCode()).thenReturn(status);
            when(info.headers()).thenReturn(headers);
            var subscriber = handler.apply(info);
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long count) {
                    while (count-- > 0 && !cancelled && delivered < bytes.length) {
                        int length = Math.min(CHUNK_SIZE, bytes.length - delivered);
                        var chunk = ByteBuffer.wrap(bytes, delivered, length).slice();
                        delivered += length;
                        subscriber.onNext(List.of(chunk));
                        if (delivered == bytes.length) {
                            subscriber.onComplete();
                        }
                    }
                }

                @Override
                public void cancel() {
                    cancelled = true;
                }
            });
            return subscriber.getBody().thenApply(body -> {
                HttpResponse<InputStream> response = mock(HttpResponse.class);
                when(response.statusCode()).thenReturn(status);
                when(response.headers()).thenReturn(headers);
                when(response.body()).thenReturn(body);
                return response;
            }).toCompletableFuture();
        }
    }
}
