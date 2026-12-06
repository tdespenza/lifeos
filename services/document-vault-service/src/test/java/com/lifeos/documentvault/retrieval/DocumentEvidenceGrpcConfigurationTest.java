package com.lifeos.documentvault.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.lifeos.grpc.document.v1.DocumentRetrievalServiceGrpc;
import com.lifeos.grpc.document.v1.DocumentRetrievalServiceGrpc.DocumentRetrievalServiceBlockingStub;
import io.grpc.Server;
import io.micrometer.observation.ObservationRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class DocumentEvidenceGrpcConfigurationTest {

    @Test
    void enabledPropertiesRegisterBothProductionEndpointsWithoutStartingAListener(@TempDir Path scratch) throws Exception {
        var certificate = scratch.resolve("certificate.pem");
        var key = scratch.resolve("key.pem");
        createFixtureIdentity(scratch.resolve("tls.p12"), certificate, key);
        Class<?> assistantConfig =
                Class.forName("com.lifeos.assistant.retrieval.AssistantVaultEvidenceConfiguration");

        new ApplicationContextRunner()
                .withUserConfiguration(assistantConfig, DocumentEvidenceGrpcConfiguration.class)
                .withBean(DocumentEvidenceService.class, () -> mock(DocumentEvidenceService.class))
                .withBean(ObservationRegistry.class, () -> ObservationRegistry.NOOP)
                .withPropertyValues(
                        "assistant.document-evidence-grpc.enabled=true",
                        "assistant.document-evidence-grpc.host=localhost",
                        "assistant.document-evidence-grpc.certificate-chain=" + certificate,
                        "assistant.document-evidence-grpc.private-key=" + key,
                        "assistant.document-evidence-grpc.trust-certificate-collection=" + certificate,
                        "assistant.document-evidence-grpc.workload-token=fixture-credential",
                        "document-vault.evidence-grpc.enabled=true",
                        "document-vault.evidence-grpc.certificate-chain=" + certificate,
                        "document-vault.evidence-grpc.private-key=" + key,
                        "document-vault.evidence-grpc.trust-certificate-collection=" + certificate,
                        "document-vault.evidence-grpc.workload-token=fixture-credential")
                .withInitializer(context -> context.addBeanFactoryPostProcessor(beans -> {
                    // Exercise construction and service registration without binding a TCP socket.
                    if (beans.containsBeanDefinition("documentEvidenceServer")) {
                        var definition = (AbstractBeanDefinition) beans.getBeanDefinition("documentEvidenceServer");
                        definition.setInitMethodName(null);
                    }
                }))
                .run(context -> {
                    assertThat(context).hasSingleBean(DocumentRetrievalServiceBlockingStub.class);
                    assertThat(context).hasSingleBean(Server.class);
                    assertThat(context.getBean(Server.class).getServices())
                            .singleElement().satisfies(service -> assertThat(service.getServiceDescriptor().getName())
                                    .isEqualTo(DocumentRetrievalServiceGrpc.SERVICE_NAME));
                });
    }

    private static void createFixtureIdentity(Path store, Path certificate, Path key) throws Exception {
        String fixturePassword = "fixture-only";
        var tool = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=localhost",
                "-validity", "1", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", fixturePassword)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            assertThat(tool.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(tool.exitValue()).isZero();
        } finally {
            if (tool.isAlive()) {
                tool.destroyForcibly().waitFor();
            }
        }
        var identity = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            identity.load(input, fixturePassword.toCharArray());
        }
        writePem(certificate, "CERTIFICATE", identity.getCertificate("fixture").getEncoded());
        writePem(key, "PRIVATE KEY", identity.getKey("fixture", fixturePassword.toCharArray()).getEncoded());
    }

    private static void writePem(Path file, String type, byte[] der) throws Exception {
        var encoder = Base64.getMimeEncoder(64, new byte[]{'\n'});
        Files.writeString(file, "-----BEGIN " + type + "-----\n"
                + encoder.encodeToString(der) + "\n-----END " + type + "-----\n");
    }
}
