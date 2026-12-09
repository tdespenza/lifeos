package com.lifeos.gateway.graphql;

import com.lifeos.gateway.observability.CorrelationIdSupport;
import com.lifeos.gateway.auth.GatewayAuthenticatedSubject;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** Copies the authenticated request token into the per-request GraphQL context only. */
@Component
public class DashboardGraphQlContextConfiguration implements WebGraphQlInterceptor {

    @Override
    public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
        String authorization = (String) request.getAttributes().get(DashboardGraphQlSecurityFilter.AUTHORIZATION_ATTRIBUTE);
        GatewayAuthenticatedSubject subject = (GatewayAuthenticatedSubject)
                request.getAttributes().get(DashboardGraphQlSecurityFilter.SUBJECT_ATTRIBUTE);
        if (subject == null || authorization == null) {
            return Mono.error(new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "Authentication required"));
        }
        String correlationId = (String) request.getAttributes().get(CorrelationIdSupport.REQUEST_ATTRIBUTE);
        request.configureExecutionInput((executionInput, builder) -> builder.graphQLContext(context ->
                        context.put(DashboardGraphQlSecurityFilter.AUTHORIZATION_ATTRIBUTE, authorization)
                                .put(DashboardGraphQlSecurityFilter.SUBJECT_ATTRIBUTE, subject)
                                .put(CorrelationIdSupport.REQUEST_ATTRIBUTE, correlationId))
                .build());
        return chain.next(request);
    }
}
