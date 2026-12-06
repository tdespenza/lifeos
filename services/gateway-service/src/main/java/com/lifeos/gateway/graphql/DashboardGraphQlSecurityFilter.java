package com.lifeos.gateway.graphql;

import com.lifeos.gateway.auth.GatewayAuthenticatedSubject;
import com.lifeos.gateway.auth.GatewayAuthenticationDependencyUnavailableException;
import com.lifeos.gateway.auth.GatewayAuthenticationFailureException;
import com.lifeos.gateway.auth.GatewayAuthenticationService;
import com.lifeos.gateway.ratelimit.GatewayRateLimitDependencyUnavailableException;
import com.lifeos.gateway.ratelimit.GatewayRateLimiter;
import com.lifeos.gateway.observability.CorrelationIdSupport;
import com.lifeos.gateway.routing.GatewayRoute;
import com.lifeos.gateway.ratelimit.GatewayRateLimitExceededException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.PathContainer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/** Applies the same authentication and rate-limit boundary to GraphQL as REST routes. */
@Component
public class DashboardGraphQlSecurityFilter extends OncePerRequestFilter {

    static final String AUTHORIZATION_ATTRIBUTE = DashboardGraphQlSecurityFilter.class.getName() + ".authorization";
    static final String SUBJECT_ATTRIBUTE = DashboardGraphQlSecurityFilter.class.getName() + ".subject";
    private static final GatewayRoute ROUTE = new GatewayRoute(
            "graphql-dashboard", "/graphql", URI.create("http://graphql.internal"), true, Set.of("POST"));

    private final GatewayAuthenticationService authenticationService;
    private final GatewayRateLimiter rateLimiter;
    private final PathPattern path;

    public DashboardGraphQlSecurityFilter(
            GatewayAuthenticationService authenticationService,
            GatewayRateLimiter rateLimiter,
            @Value("${spring.graphql.http.path:/graphql}") String path) {
        this.authenticationService = authenticationService;
        this.rateLimiter = rateLimiter;
        this.path = PathPatternParser.defaultInstance.parse(path);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        PathContainer requestPath = ServletRequestPathUtils.parse(request).pathWithinApplication();
        if (!path.matches(requestPath)) {
            filterChain.doFilter(request, response);
            return;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            response.setStatus(HttpStatus.METHOD_NOT_ALLOWED.value());
            response.setHeader(HttpHeaders.ALLOW, "POST");
            return;
        }
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        try {
            rateLimiter.check(ROUTE, request, null);
            GatewayAuthenticatedSubject subject = authenticationService.authenticate(ROUTE, authorization);
            rateLimiter.check(ROUTE, request, subject);
            request.setAttribute(SUBJECT_ATTRIBUTE, subject);
            request.setAttribute(AUTHORIZATION_ATTRIBUTE, authorization);
            filterChain.doFilter(request, response);
        } catch (GatewayRateLimitExceededException exception) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Integer.toString(exception.getRetryAfterSeconds()));
            error(response, request, HttpStatus.TOO_MANY_REQUESTS, "GraphQL rate limit exceeded", true);
        } catch (GatewayAuthenticationFailureException exception) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            error(response, request, HttpStatus.UNAUTHORIZED, "Authentication required", false);
        } catch (GatewayAuthenticationDependencyUnavailableException
                | GatewayRateLimitDependencyUnavailableException exception) {
            response.setHeader(HttpHeaders.RETRY_AFTER, "5");
            error(response, request, HttpStatus.SERVICE_UNAVAILABLE, "GraphQL gateway dependency unavailable", true);
        }
    }

    private static void error(
            HttpServletResponse response,
            HttpServletRequest request,
            HttpStatus status,
            String message,
            boolean retryable)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType("application/json");
        String correlationId = (String) request.getAttribute(CorrelationIdSupport.REQUEST_ATTRIBUTE);
        if (correlationId != null) {
            response.setHeader(CorrelationIdSupport.HEADER_NAME, correlationId);
        }
        response.getWriter().write("{\"error\":\"" + message + "\",\"retryable\":" + retryable + "}");
    }
}
