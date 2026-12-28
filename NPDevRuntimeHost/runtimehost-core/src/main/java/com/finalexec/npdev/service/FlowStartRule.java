package com.finalexec.npdev.service;

import com.npdev.dsl.v1.compiled.CompiledFlow;

import java.util.Collection;
import java.util.Locale;
import java.util.Optional;

/** Which flows a person, a key or an agent may start by name. */
public final class FlowStartRule {

    private FlowStartRule() {
    }

    /**
     * The flow the kernel runs for {@code name}. The kernel trims the name and ignores its case, so a check that compares
     * it any other way finds nothing for {@code "Purge "} and lets the start through.
     */
    public static Optional<CompiledFlow> find(Collection<CompiledFlow> flows, String name) {
        String wanted = normalize(name);
        return flows.stream().filter(flow -> wanted.equals(normalize(flow.getName()))).findFirst();
    }

    private static String normalize(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * {@code expose: api} (the default) and not {@code runAs: "system"}. The model validator lets a flow with a trigger
     * keep the default expose, but a start by name would run its steps with the system principal's rights for whoever
     * asked: such a flow starts only from its trigger or a callFlow step.
     */
    public static boolean startableByName(CompiledFlow flow) {
        return (flow.getExpose() == null || "api".equals(flow.getExpose())) && !"system".equals(flow.getRunAs());
    }

    /** A screen may also start an {@code expose: ui} flow, but neither an internal one nor one that runs as the system. */
    public static boolean startableFromScreen(CompiledFlow flow) {
        return !"internal".equals(flow.getExpose()) && !"system".equals(flow.getRunAs());
    }
}
