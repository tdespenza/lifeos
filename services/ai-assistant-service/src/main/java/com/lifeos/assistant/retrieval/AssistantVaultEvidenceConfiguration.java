package com.lifeos.assistant.retrieval;

import com.lifeos.grpc.document.v1.DocumentEvidenceContract;
import com.lifeos.grpc.document.v1.DocumentRetrievalServiceGrpc;
import com.lifeos.grpc.document.v1.DocumentRetrievalServiceGrpc.DocumentRetrievalServiceBlockingStub;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.File;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "assistant.document-evidence-grpc", name = "enabled", havingValue = "true")
class AssistantVaultEvidenceConfiguration {

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel documentEvidenceChannel(
            @Value("${assistant.document-evidence-grpc.host}") String host,
            @Value("${assistant.document-evidence-grpc.port:10087}") int port,
            @Value("${assistant.document-evidence-grpc.certificate-chain}") File certificate,
            @Value("${assistant.document-evidence-grpc.private-key}") File key,
            @Value("${assistant.document-evidence-grpc.trust-certificate-collection}") File trust,
            @Value("${assistant.document-evidence-grpc.workload-token}") String token) throws IOException {
        if (host.isBlank() || port < 1024 || port > 65535 || token.isBlank() || token.length() > 512) {
            throw new IllegalArgumentException("invalid assistant evidence gRPC configuration");
        }
        return NettyChannelBuilder.forAddress(host, port)
                .sslContext(GrpcSslContexts.forClient().trustManager(trust).keyManager(certificate, key).build())
                .maxInboundMessageSize(DocumentEvidenceContract.MAX_RESPONSE_BYTES)
                .disableRetry()
                .build();
    }

    @Bean
    DocumentRetrievalServiceBlockingStub documentEvidenceStub(
            @Qualifier("documentEvidenceChannel") ManagedChannel channel) {
        return DocumentRetrievalServiceGrpc.newBlockingStub(channel);
    }
}
