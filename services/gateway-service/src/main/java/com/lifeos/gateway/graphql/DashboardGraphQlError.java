package com.lifeos.gateway.graphql;

import graphql.ErrorType;
import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import graphql.language.SourceLocation;
import java.util.Map;

/** Safe client-facing errors for the dashboard request and execution boundaries. */
enum DashboardGraphQlError {
    INVALID_REQUEST("Invalid GraphQL request"),
    INVALID_OPERATION("Select a supported GraphQL operation"),
    INVALID_INPUT("Use input values that match the GraphQL schema"),
    SCHEMA_VALIDATION_FAILED("Check the highlighted selection against the GraphQL schema"),
    QUERY_LIMIT_EXCEEDED("Reduce the GraphQL selection to fit the query limits"),
    REQUEST_TOO_LARGE("GraphQL request exceeds the size limit"),
    REQUEST_CAPACITY_EXCEEDED("GraphQL request capacity exceeded"),
    EXECUTION_FAILED("GraphQL execution failed");

    private final String message;

    DashboardGraphQlError(String message) {
        this.message = message;
    }

    GraphQLError asError() {
        return asError(null);
    }

    GraphQLError asError(SourceLocation location) {
        var builder = GraphqlErrorBuilder.newError()
                .message(message)
                .errorType(switch (this) {
                    case EXECUTION_FAILED -> ErrorType.DataFetchingException;
                    case REQUEST_CAPACITY_EXCEEDED -> ErrorType.ExecutionAborted;
                    default -> ErrorType.ValidationError;
                })
                .extensions(Map.of("code", name()));
        if (location != null) {
            builder.location(new SourceLocation(location.getLine(), location.getColumn()));
        }
        return builder.build();
    }
}
