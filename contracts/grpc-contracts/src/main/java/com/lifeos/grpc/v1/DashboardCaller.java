package com.lifeos.grpc.v1;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.util.UUID;
import java.util.regex.Pattern;

/** Carries the Identity proof used by the producer's ordinary caller authorization. */
public record DashboardCaller(UUID sessionId, String authenticationMethod, String accessTokenProof) {

    public static final Context.Key<DashboardCaller> CONTEXT = Context.key("lifeos-dashboard-caller");

    private static final Metadata.Key<String> SESSION = key("x-lifeos-dashboard-session");
    private static final Metadata.Key<String> METHOD = key("x-lifeos-dashboard-authentication-method");
    private static final Metadata.Key<String> PROOF = key("x-lifeos-dashboard-access-token-proof");
    private static final Pattern METHOD_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern PROOF_PATTERN = Pattern.compile("[0-9a-f]{64}");

    public DashboardCaller {
        if (sessionId == null || authenticationMethod == null || accessTokenProof == null
                || !METHOD_PATTERN.matcher(authenticationMethod).matches()
                || !PROOF_PATTERN.matcher(accessTokenProof).matches()) {
            throw new IllegalArgumentException("invalid dashboard caller proof");
        }
    }

    public void writeTo(Metadata headers) {
        headers.put(SESSION, sessionId.toString());
        headers.put(METHOD, authenticationMethod);
        headers.put(PROOF, accessTokenProof);
    }

    public static DashboardCaller current() {
        var caller = CONTEXT.get();
        if (caller == null) {
            throw Status.UNAUTHENTICATED.asRuntimeException();
        }
        return caller;
    }

    /** Install on the dashboard service behind the existing workload authentication interceptor. */
    public static ServerInterceptor interceptor() {
        return new ServerInterceptor() {
            @Override
            public <Request, Response> ServerCall.Listener<Request> interceptCall(
                    ServerCall<Request, Response> call, Metadata headers, ServerCallHandler<Request, Response> next) {
                String session = headers.get(SESSION);
                DashboardCaller caller;
                try {
                    if (session == null || session.length() != 36) {
                        throw new IllegalArgumentException("invalid dashboard session");
                    }
                    caller = new DashboardCaller(UUID.fromString(session), headers.get(METHOD), headers.get(PROOF));
                } catch (IllegalArgumentException exception) {
                    call.close(Status.UNAUTHENTICATED, new Metadata());
                    return new ServerCall.Listener<>() {};
                }
                return Contexts.interceptCall(Context.current().withValue(CONTEXT, caller), call, headers, next);
            }
        };
    }

    private static Metadata.Key<String> key(String name) {
        return Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER);
    }

    @Override
    public String toString() {
        return "DashboardCaller[redacted]";
    }
}
