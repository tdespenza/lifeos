package com.lifeos.grpc.document.v1;

import io.grpc.Metadata;

/** Credentials are carried only on the mutually authenticated internal channel. */
public final class DocumentEvidenceTransport {

    public static final Metadata.Key<String> WORKLOAD_TOKEN = asciiHeader("x-lifeos-workload-token");
    public static final Metadata.Key<String> AUTHORIZATION = asciiHeader("authorization");

    private DocumentEvidenceTransport() {}

    public static Metadata.Key<String> asciiHeader(String name) {
        return Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER);
    }
}
