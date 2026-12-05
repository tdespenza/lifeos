package com.lifeos.gateway.graphql;

import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import graphql.GraphQLError;
import graphql.execution.AbortExecutionException;
import graphql.execution.NonNullableValueCoercedAsNullException;
import graphql.execution.UnknownOperationException;
import graphql.execution.instrumentation.InstrumentationContext;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationExecutionParameters;
import graphql.execution.instrumentation.parameters.InstrumentationValidationParameters;
import graphql.language.Field;
import graphql.language.FragmentDefinition;
import graphql.language.FragmentSpread;
import graphql.language.InlineFragment;
import graphql.language.NodeUtil;
import graphql.language.OperationDefinition;
import graphql.language.Selection;
import graphql.language.SelectionSet;
import graphql.schema.CoercingParseValueException;
import graphql.validation.ValidationError;
import graphql.validation.ValidationErrorType;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.springframework.stereotype.Component;

/** Stops costly selection expansion before GraphQL Java validates or executes the document. */
@Component
class DashboardQueryLimits extends SimplePerformantInstrumentation {

    private static final int MAX_DEPTH = 8;
    private static final int MAX_COMPLEXITY = 100;
    private static final int MAX_EXPANDED_SELECTIONS = 2 * MAX_COMPLEXITY;

    @Override
    public InstrumentationContext<List<ValidationError>> beginValidation(
            InstrumentationValidationParameters parameters, InstrumentationState state) {
        var document = parameters.getDocument();
        var fragments = NodeUtil.getFragmentsByName(document);
        for (var operation : document.getDefinitionsOfType(OperationDefinition.class)) {
            new Budget(fragments).visit(operation.getSelectionSet(), 1);
        }
        return super.beginValidation(parameters, state);
    }

    @Override
    public CompletableFuture<ExecutionResult> instrumentExecutionResult(
            ExecutionResult result, InstrumentationExecutionParameters parameters, InstrumentationState state) {
        if (result.getErrors().isEmpty()) {
            return CompletableFuture.completedFuture(result);
        }
        if (result.isDataPresent()) {
            return CompletableFuture.completedFuture(new ExecutionResultImpl(
                    result.getData(), List.of(DashboardGraphQlError.EXECUTION_FAILED.asError())));
        }
        var error = result.getErrors().getFirst();
        var locations = error.getLocations();
        var safeError = requestError(error).asError(locations == null || locations.isEmpty() ? null : locations.getFirst());
        return CompletableFuture.completedFuture(new ExecutionResultImpl(safeError));
    }

    private static DashboardGraphQlError requestError(GraphQLError error) {
        if (error.getExtensions() != null && DashboardGraphQlError.QUERY_LIMIT_EXCEEDED.name()
                .equals(error.getExtensions().get("code"))) {
            return DashboardGraphQlError.QUERY_LIMIT_EXCEEDED;
        }
        if (error instanceof UnknownOperationException) {
            return DashboardGraphQlError.INVALID_OPERATION;
        }
        if (error instanceof CoercingParseValueException || error instanceof NonNullableValueCoercedAsNullException) {
            return DashboardGraphQlError.INVALID_INPUT;
        }
        if (error instanceof ValidationError validation
                && validation.getValidationErrorType() instanceof ValidationErrorType type) {
            return switch (type) {
                case UnknownOperation, DuplicateOperationName, LoneAnonymousOperationViolation ->
                        DashboardGraphQlError.INVALID_OPERATION;
                case WrongType, VariableTypeMismatch, BadValueForDefaultArg, NullValueForNonNullArgument ->
                        DashboardGraphQlError.INVALID_INPUT;
                default -> DashboardGraphQlError.SCHEMA_VALIDATION_FAILED;
            };
        }
        return DashboardGraphQlError.INVALID_REQUEST;
    }

    private static final class Budget {

        private final Map<String, FragmentDefinition> fragments;
        private int remainingSelections = MAX_EXPANDED_SELECTIONS;
        private int remainingFields = MAX_COMPLEXITY;
        private String dashboardKey;

        Budget(Map<String, FragmentDefinition> fragments) {
            this.fragments = fragments;
        }

        void visit(SelectionSet selections, int depth) {
            if (selections == null) {
                return;
            }
            for (var selection : selections.getSelections()) {
                if (--remainingSelections < 0) {
                    throw rejected(selection);
                }
                switch (selection) {
                    case Field field -> {
                        if (--remainingFields < 0 || depth > MAX_DEPTH) {
                            throw rejected(selection);
                        }
                        if (depth == 1 && field.getName().equals("dashboard")) {
                            if (dashboardKey != null && !dashboardKey.equals(field.getResultKey())) {
                                throw rejected(selection);
                            }
                            dashboardKey = field.getResultKey();
                        }
                        visit(field.getSelectionSet(), depth + 1);
                    }
                    case InlineFragment fragment -> visit(fragment.getSelectionSet(), depth);
                    case FragmentSpread spread -> {
                        var fragment = fragments.get(spread.getName());
                        if (fragment != null) {
                            visit(fragment.getSelectionSet(), depth);
                        }
                    }
                    default -> throw rejected(selection);
                }
            }
        }

        private static AbortExecutionException rejected(Selection<?> selection) {
            return new AbortExecutionException(List.of(
                    DashboardGraphQlError.QUERY_LIMIT_EXCEEDED.asError(selection.getSourceLocation())));
        }
    }
}
