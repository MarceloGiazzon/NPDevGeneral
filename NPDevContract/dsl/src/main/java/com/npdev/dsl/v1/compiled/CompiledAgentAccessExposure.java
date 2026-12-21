package com.npdev.dsl.v1.compiled;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Compiled form of {@code AgentAccessExposureAst} -- one concept, flow, aggregate, dashboard or task inbox offered to agents. */
public final class CompiledAgentAccessExposure {
    private final String concept;
    private final String flow;
    private final String aggregate;
    private final String dashboard;
    private final boolean tasks;
    private final List<String> operations;
    private final List<String> fields;
    private final List<String> roles;
    private final String description;
    private final boolean confirmWrites;

    public CompiledAgentAccessExposure(String concept, String flow, List<String> operations, List<String> fields,
            List<String> roles, String description, boolean confirmWrites) {
        this(concept, flow, null, operations, fields, roles, description, confirmWrites);
    }

    public CompiledAgentAccessExposure(String concept, String flow, String aggregate, List<String> operations,
            List<String> fields, List<String> roles, String description, boolean confirmWrites) {
        this(concept, flow, aggregate, null, false, operations, fields, roles, description, confirmWrites);
    }

    /** SURF-3: adds {@code dashboard} (a screens[] name) and {@code tasks} (the caller's human-task inbox). */
    public CompiledAgentAccessExposure(String concept, String flow, String aggregate, String dashboard, boolean tasks,
            List<String> operations, List<String> fields, List<String> roles, String description,
            boolean confirmWrites) {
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

    /** SURF-5: the {@code screens[]} name of the dashboard offered as {@code get_dashboard_<name>}; null otherwise. */
    public String getDashboard() { return dashboard; }

    /** SURF-6: true when the caller's human-task inbox is offered (list_my_tasks / get_task / complete_task). */
    public boolean isTasks() { return tasks; }

    public List<String> getOperations() { return Collections.unmodifiableList(operations); }

    public List<String> getFields() { return Collections.unmodifiableList(fields); }

    public List<String> getRoles() { return Collections.unmodifiableList(roles); }

    public String getDescription() { return description; }

    public boolean getConfirmWrites() { return confirmWrites; }
}
