package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.ast.FlowAst;
import com.npdev.dsl.v1.ast.StepAst;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A {@code $name} in a flow step must have a source: a key the engine itself puts in the flow state, or an {@code
 * output}, {@code errorTarget}, {@code awaitRef} or loop item that some step of the same flow declares. Without one
 * the engine does not fail where the typo is: a value slot receives the text {@code "$name"} itself and a condition
 * reads nothing.
 *
 * <p>The check is flow-wide and ignores order and branches: it refuses only a name nothing in the flow produces.
 * State keys are case-sensitive at runtime, so they are here.
 */
final class FlowReferenceValidation {

    /** The keys the kernel seeds (KernelRunner, FlowActor) or an await / event step writes besides its own output. */
    private static final Set<String> ENGINE_KEYS = Set.of(
            "input", "last", "lastEvent", "executionId", "correlationId", "causationId", "tenantId", "actorId",
            "actorRoles", "actorSystem", "_npdevEntityName");

    /** A value that is wholly one reference. Anything else starting with "$" is ordinary text. */
    private static final Pattern WHOLE_REFERENCE = Pattern.compile("\\$([A-Za-z_][\\w-]*)(\\.[\\w-]+)*");
    /** A reference inside an expression. */
    private static final Pattern EXPRESSION_REFERENCE = Pattern.compile("(?<![$\\w])\\$([A-Za-z_]\\w*)");
    private static final Pattern QUOTED = Pattern.compile("'(?:\\\\.|[^'\\\\])*'|\"(?:\\\\.|[^\"\\\\])*\"");

    private FlowReferenceValidation() {
    }

    static void validate(FlowAst flow, List<String> errors) {
        Set<String> sources = new LinkedHashSet<>(ENGINE_KEYS);
        collectSources(flow.getSteps(), sources);
        check(flow, flow.getSteps(), sources, errors);
    }

    private static void collectSources(List<StepAst> steps, Set<String> sources) {
        if (steps == null) {
            return;
        }
        for (StepAst step : steps) {
            if (step == null) {
                continue;
            }
            addKey(sources, step.getOutput());
            addKey(sources, step.getErrorTarget());
            String type = SemanticValidator.normalize(step.getType());
            if ("await".equals(type)) {
                String awaited = isBlank(step.getAwaitRef()) ? "awaitedEvent" : step.getAwaitRef();
                addKey(sources, awaited);
                addKey(sources, awaited.trim() + "Envelope");
            }
            if ("foreach".equals(type) || ("map".equals(type) && !isBlank(step.getCollectionRef()))) {
                addKey(sources, isBlank(step.getItemKey()) ? "item" : step.getItemKey());
            }
            for (List<StepAst> nested : nestedStepLists(step)) {
                collectSources(nested, sources);
            }
        }
    }

    private static void check(FlowAst flow, List<StepAst> steps, Set<String> sources, List<String> errors) {
        if (steps == null) {
            return;
        }
        for (StepAst step : steps) {
            if (step == null) {
                continue;
            }
            for (String name : referencedNames(step)) {
                if (!sources.contains(name)) {
                    errors.add("Flow " + flow.getName() + " step " + step.getName() + ": $" + name
                            + " has no source -- no step of this flow writes it and the engine does not set it"
                            + " -- suggestedFix: " + fix(name, sources));
                }
            }
            for (List<StepAst> nested : nestedStepLists(step)) {
                check(flow, nested, sources, errors);
            }
        }
    }

    private static Set<String> referencedNames(StepAst step) {
        List<String> values = new ArrayList<>();
        values.add(step.getInput());
        values.add(step.getId());
        values.add(step.getCollectionRef());
        values.add(step.getPayload());
        values.add(step.getDedupeKey());
        if (step.getArgs() != null) {
            values.addAll(step.getArgs());
        }
        if (step.getData() != null) {
            values.addAll(step.getData().values());
        }
        if (step.getAwaitPayloadMatch() != null) {
            values.addAll(step.getAwaitPayloadMatch().values());
        }
        if (step.getParams() != null) {
            values.addAll(step.getParams().values());
        }
        for (Object value : step.getFieldValues().values()) {
            if (value instanceof String text) {
                values.add(text);
            }
        }
        if (step.getCapabilityPolicy() != null) {
            values.add(step.getCapabilityPolicy().getIdempotencyKeyField());
        }

        List<String> expressions = new ArrayList<>();
        expressions.add(step.getCondition());
        // returnValue is a set step's expression, and a return step's single value.
        if ("set".equals(SemanticValidator.normalize(step.getType()))) {
            expressions.add(step.getReturnValue());
        } else {
            values.add(step.getReturnValue());
        }

        Set<String> names = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null) {
                Matcher reference = WHOLE_REFERENCE.matcher(value.trim());
                if (reference.matches()) {
                    names.add(reference.group(1));
                }
            }
        }
        for (String expression : expressions) {
            if (expression != null) {
                Matcher reference = EXPRESSION_REFERENCE.matcher(QUOTED.matcher(expression).replaceAll("''"));
                while (reference.find()) {
                    names.add(reference.group(1));
                }
            }
        }
        return names;
    }

    private static String fix(String name, Set<String> sources) {
        for (String source : sources) {
            if (source.equalsIgnoreCase(name)) {
                return "write $" + source + " (names are case-sensitive)";
            }
        }
        return "write $input." + name + " for a field of the flow's input, or the output name of the step that"
                + " produces it";
    }

    private static List<List<StepAst>> nestedStepLists(StepAst step) {
        List<List<StepAst>> nested = new ArrayList<>();
        nested.add(step.getThenSteps());
        nested.add(step.getElseSteps());
        nested.add(step.getLoopSteps());
        nested.add(step.getOnFailureSteps());
        nested.add(step.getOnTimeoutSteps());
        return nested;
    }

    private static void addKey(Set<String> sources, String ref) {
        if (isBlank(ref)) {
            return;
        }
        String key = ref.trim();
        sources.add(key.startsWith("$") ? key.substring(1) : key);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
