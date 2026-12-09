package com.lifeos.gateway.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class DashboardGrpcClientTest {

    @Test
    void startsWithoutGrpcByDefaultAndRequiresCredentialsWhenEnabled() {
        var context = new ApplicationContextRunner().withUserConfiguration(Bindings.class, DashboardGrpcClient.class);
        context.run(disabled -> assertThat(disabled).hasNotFailed().doesNotHaveBean(DashboardGrpcClient.class));
        context.withPropertyValues("gateway.dashboard.grpc.enabled=true")
                .run(enabled -> assertThat(enabled).hasFailed().getFailure()
                        .hasRootCauseInstanceOf(IllegalStateException.class)
                        .hasStackTraceContaining("mTLS files and a workload token"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DashboardGrpcProperties.class)
    static class Bindings {}
}
