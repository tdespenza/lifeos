package com.lifeos.trustledger.anchor;

import static com.lifeos.events.v1.EventContract.CLOUD_EVENTS_SPEC_VERSION;
import static com.lifeos.events.v1.EventContract.MERKLE_ROOT_ANCHOR_REQUESTED_V1_TOPIC;
import static com.lifeos.events.v1.EventContract.MERKLE_ROOT_ANCHOR_REQUESTED_V1_TYPE;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lifeos.events.v1.CloudEventV1;
import com.lifeos.events.v1.MerkleRootAnchorRequestedV1;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.transaction.TransactionException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(value = "trust-ledger.root-anchor.enabled", havingValue = "true")
class TrustRootAnchorMessaging {

    private static final URI SOURCE = URI.create("urn:lifeos:trust-ledger");
    private static final String SUBJECT = "merkle-root-anchor";
    private static final String TRACEPARENT = "traceparent";
    private static final TypeReference<CloudEventV1<MerkleRootAnchorRequestedV1>> EVENT_TYPE =
            new TypeReference<>() {};

    private final TrustRootAnchorOutbox outbox;
    private final ObjectMapper json;
    private final KafkaTemplate<String, String> kafka;
    private final TrustRootAnchorTrace trace;
    private final MeterRegistry metrics;

    TrustRootAnchorMessaging(TrustRootAnchorOutbox outbox, ObjectMapper json, KafkaTemplate<String, String> kafka,
                             TrustRootAnchorTrace trace, MeterRegistry metrics) {
        this.outbox = outbox;
        this.json = json;
        this.kafka = kafka;
        this.trace = trace;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "1s")
    public void relay() {
        outbox.claim().ifPresent(event -> trace.run("outbox", event.traceparent(), () -> {
            metrics.timer("trust.root.anchor.outbox.age").record(Duration.between(event.createdAt(), OffsetDateTime.now()));
            boolean published = event.attempt() <= TrustRootAnchorOutbox.MAX_ATTEMPTS && publish(event);
            if (outbox.finish(event, published) && !published && event.attempt() >= TrustRootAnchorOutbox.MAX_ATTEMPTS) {
                metrics.counter("trust.root.anchor.exhausted", "stage", "outbox").increment();
            }
        }));
    }

    @Scheduled(fixedDelayString = "1m")
    public void prune() {
        outbox.prune();
    }

    private boolean publish(TrustRootAnchorOutbox.Event event) {
        var envelope = new CloudEventV1<>(event.id(), CLOUD_EVENTS_SPEC_VERSION, SOURCE,
                MERKLE_ROOT_ANCHOR_REQUESTED_V1_TYPE, SUBJECT, event.createdAt().toInstant(),
                "application/json", event.id(), new MerkleRootAnchorRequestedV1(event.requestId()));
        try {
            var record = new ProducerRecord<>(MERKLE_ROOT_ANCHOR_REQUESTED_V1_TOPIC,
                    event.requestId().toString(), json.writeValueAsString(envelope));
            String traceparent = TrustRootAnchorTrace.capture();
            if (traceparent != null) {
                record.headers().add(TRACEPARENT, traceparent.getBytes(StandardCharsets.US_ASCII));
            }
            kafka.send(record).get(10, TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (com.fasterxml.jackson.core.JsonProcessingException | ExecutionException | TimeoutException
                 | org.springframework.kafka.KafkaException | org.apache.kafka.common.KafkaException failure) {
            return false;
        }
    }

    @KafkaListener(topics = MERKLE_ROOT_ANCHOR_REQUESTED_V1_TOPIC, groupId = "trust-ledger-merkle-root-anchor-v1",
            containerFactory = "trustLedgerKafkaListenerContainerFactory")
    public void receive(ConsumerRecord<String, String> record) {
        var header = record.headers().lastHeader(TRACEPARENT);
        String traceparent = header == null || header.value() == null || header.value().length != 55
                ? null : new String(header.value(), StandardCharsets.US_ASCII);
        trace.run("consumer", traceparent, () -> accept(record));
    }

    private void accept(ConsumerRecord<String, String> record) {
        if (record.value() == null || record.value().length() > 1024) {
            throw new IllegalArgumentException("Invalid root-anchor event");
        }
        CloudEventV1<MerkleRootAnchorRequestedV1> event;
        try {
            event = json.readValue(record.value(), EVENT_TYPE);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalArgumentException("Invalid root-anchor event");
        }
        if (event == null || !SOURCE.equals(event.source()) || !SUBJECT.equals(event.subject())
                || !MERKLE_ROOT_ANCHOR_REQUESTED_V1_TYPE.equals(event.type())
                || !event.data().requestId().toString().equals(record.key())) {
            throw new IllegalArgumentException("Invalid root-anchor event");
        }
        try {
            outbox.receive(event.id(), event.data().requestId());
        } catch (DataAccessException | TransactionException failure) {
            throw new IllegalStateException("Root anchor inbox database unavailable");
        }
    }
}
