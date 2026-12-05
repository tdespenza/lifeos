package com.lifeos.gateway.graphql;

import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import graphql.GraphqlErrorBuilder;
import graphql.execution.AbortExecutionException;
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
import graphql.language.SelectionSet;
import graphql.validation.ValidationError;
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
        var error = GraphqlErrorBuilder.newError()
                .message(result.isDataPresent() ? "GraphQL execution failed" : "Invalid GraphQL request")
                .build();
        return CompletableFuture.completedFuture(result.isDataPresent()
                ? new ExecutionResultImpl(result.getData(), List.of(error))
                : new ExecutionResultImpl(error));
    }

    private static final class Budget {

        private final Map<String, FragmentDefinition> fragments;
        private int remainingSelections = MAX_EXPANDED_SELECTIONS;
        private int remainingFields = MAX_COMPLEXITY;
        private boolean dashboardSelected;

        Budget(Map<String, FragmentDefinition> fragments) {
            this.fragments = fragments;
        }

        void visit(SelectionSet selections, int depth) {
            if (selections == null) {
                return;
            }
            for (var selection : selections.getSelections()) {
                if (--remainingSelections < 0) {
                    throw rejected();
                }
                switch (selection) {
                    case Field field -> {
                        if (--remainingFields < 0 || depth > MAX_DEPTH) {
                            throw rejected();
                        }
                        if (depth == 1 && field.getName().equals("dashboard")) {
                            if (dashboardSelected) {
                                throw rejected();
                            }
                            dashboardSelected = true;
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
                    default -> throw rejected();
                }
            }
        }

        private static AbortExecutionException rejected() {
            return new AbortExecutionException("Invalid GraphQL request");
        }
    }
}
