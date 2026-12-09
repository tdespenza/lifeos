package com.lifeos.documentvault.retrieval;

import com.lifeos.grpc.document.v1.DocumentEvidenceContract;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.micrometer.observation.ObservationRegistry;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "document-vault.evidence-grpc", name = "enabled", havingValue = "true")
class DocumentEvidenceGrpcConfiguration {

    @Bean(destroyMethod = "shutdown")
    ExecutorService documentEvidenceExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Bean(initMethod = "start", destroyMethod = "shutdownNow")
    Server documentEvidenceServer(
            DocumentEvidenceService evidence, ObservationRegistry observations, ExecutorService documentEvidenceExecutor,
            @Value("${document-vault.evidence-grpc.port:10087}") int port,
            @Value("${document-vault.evidence-grpc.certificate-chain}") File certificate,
            @Value("${document-vault.evidence-grpc.private-key}") File key,
            @Value("${document-vault.evidence-grpc.trust-certificate-collection}") File trust,
            @Value("${document-vault.evidence-grpc.workload-token}") String token) throws IOException {
        if (port < 1024 || port > 65535 || token.isBlank() || token.length() > 512) {
            throw new IllegalArgumentException("invalid Document Vault evidence gRPC configuration");
        }
        var service = new DocumentEvidenceGrpcService(token, evidence, observations);
        var tls = GrpcSslContexts.forServer(certificate, key).trustManager(trust).clientAuth(ClientAuth.REQUIRE).build();
        return NettyServerBuilder.forPort(port)
                .sslContext(tls)
                .maxInboundMessageSize(DocumentEvidenceContract.MAX_REQUEST_BYTES)
                .maxInboundMetadataSize(16_384)
                .maxConcurrentCallsPerConnection(16)
                .executor(documentEvidenceExecutor)
                .addService(service)
                .intercept(service)
                .build();
    }
}
