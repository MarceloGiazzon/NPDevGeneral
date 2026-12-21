package com.npdev.dsl.v1.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One concept, flow, aggregate, dashboard or task inbox offered to agents. Exactly one of {@code concept} /
 * {@code flow} / {@code aggregate} / {@code dashboard} / {@code tasks} is set
 * (enforced by {@code AgentAccessValidation}, not here).
 */
public final class AgentAccessExposureAst {
    private final String concept;
    private final String flow;
    private final String aggregate;
    private final String dashboard;
    private final Boolean tasks;
    private final List<String> operations;
    private final List<String> fields;
    private final List<String> roles;
    private final String description;
    private final Boolean confirmWrites;

    public AgentAccessExposureAst(String concept, String flow, List<String> operations, List<String> fields,
            List<String> roles, String description, Boolean confirmWrites) {
        this(concept, flow, null, operations, fields, roles, description, confirmWrites);
    }

    public AgentAccessExposureAst(String concept, String flow, String aggregate, List<String> operations,
            List<String> fields, List<String> roles, String description, Boolean confirmWrites) {
        this(concept, flow, aggregate, null, null, operations, fields, roles, description, confirmWrites);
    }

    /** SURF-3: adds {@code dashboard} (a screens[] name) and {@code tasks} (the caller's human-task inbox). */
    public AgentAccessExposureAst(String concept, String flow, String aggregate, String dashboard, Boolean tasks,
            List<String> operations, List<String> fields, List<String> roles, String description,
            Boolean confirmWrites) {
        this.concept = concept;
        this.flow = flow;
        this.aggregate = aggregate;
        this.dashboard = dashboard;
        this.tasks = tasks;
        this.operations = operations == null ? new ArrayList<>() : new ArrayList<>(operations);
        this.fields = fields == null ? new ArrayList<>() : new ArrayList<>(fields);
        this.roles = roles == null ? new ArrayList<>() : new ArrayList<>(roles);
        this.description = description;
        this.confirmWrites = confirmWrites;
    }

    public String getConcept() { return concept; }

    public String getFlow() { return flow; }

    /** P8: an aggregate (root + owned collections) read and saved whole, in one tool call. */
    public String getAggregate() { return aggregate; }

    /** SURF-5: a {@code screens[]} name of kind {@code dashboard}; null when absent. */
    public String getDashboard() { return dashboard; }

    /** SURF-6: {@code true} when the human-task inbox is exposed; null when absent. */
    public Boolean getTasks() { return tasks; }

    public List<String> getOperations() { return Collections.unmodifiableList(operations); }

    public List<String> getFields() { return Collections.unmodifiableList(fields); }

    public List<String> getRoles() { return Collections.unmodifiableList(roles); }

    public String getDescription() { return description; }

    public Boolean getConfirmWrites() { return confirmWrites; }
}
