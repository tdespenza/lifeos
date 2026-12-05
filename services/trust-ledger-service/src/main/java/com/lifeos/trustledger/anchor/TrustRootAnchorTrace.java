package com.lifeos.trustledger.anchor;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

@Component
class TrustRootAnchorTrace {

    private static final String TRACEPARENT = "traceparent";
    private static final W3CTraceContextPropagator PROPAGATOR = W3CTraceContextPropagator.getInstance();
    private static final TextMapGetter<String> GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String carrier) {
            return List.of(TRACEPARENT);
        }

        @Override
        public String get(String carrier, String key) {
            return TRACEPARENT.equals(key) ? carrier : null;
        }
    };

    private final ObservationRegistry observations;

    TrustRootAnchorTrace(ObservationRegistry observations) {
        this.observations = observations;
    }

    static String capture() {
        AtomicReference<String> traceparent = new AtomicReference<>();
        PROPAGATOR.inject(Context.current(), traceparent, (carrier, key, value) -> {
            if (TRACEPARENT.equals(key)) {
                carrier.set(value);
            }
        });
        return traceparent.get();
    }

    void run(String stage, String traceparent, Runnable task) {
        Context parent = PROPAGATOR.extract(Context.root(), traceparent, GETTER);
        try (Scope ignored = parent.makeCurrent()) {
            Observation.createNotStarted("trust.root.anchor." + stage, observations).observe(task);
        }
    }
}
