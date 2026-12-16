package com.npdev.generator.dbconfig;

import java.util.List;

/**
 * Facts about one external hosting target -- the Java twin of one entry in
 * {@code scripts/policy/hosting-targets.json} (H2), loaded on the classpath by
 * {@link HostTargetProfiles} the same way {@link DockerEngineProfile}/{@link DockerEngineProfiles}
 * load per-DB-engine facts from {@code npdev/engine-profiles.json}. Same reasoning: per-target facts
 * belong in a profile object, never in an {@code if} chain per target (H13 anchor).
 *
 * <p>Both copies of the underlying data (this classpath resource and the CLI-facing
 * {@code scripts/policy/hosting-targets.json}) must agree -- there is exactly one place a hosting
 * fact is authored (H2's snippet), and this file is a build-time copy of it, not a second opinion.
 */
public record HostTargetProfile(
        String id,
        String label,
        int rung,
        String requiresEngine,
        Integer appMemoryMb,
        Integer sleepsAfterMin,
        String databaseKind,
        boolean persistentDisk,
        String injectsPortVar,
        boolean terminatesTls,
        boolean needsAccount,
        String needsBinary,
        String fit,
        List<String> caveats,
        String renderPlan,
        String jvmOptions,
        WakeMeasurement wakeMeasurement,
        ProviderWakeMeasurement providerWakeMeasurement
) {
    /**
     * How long the first visit after a sleep waited for the app to start, as NPDev measured it (owner decision
     * D20): {@code wakeMeasurement} on the targets that sleep in {@code hosting-targets.json}. It is NPDev's own
     * measurement, not a fact read on the provider's pages, so it lives outside {@code verification}.
     */
    public record WakeMeasurement(int seconds, int runs, String measuredAt, String conditions) {
    }

    /**
     * The same wait measured on the provider itself ({@code providerWakeMeasurement}, owner decision 2026-12-16:
     * show both numbers): the shortest and the longest of {@code runs} wake-ups. Present only on a target someone
     * really woke up; the local {@link WakeMeasurement} stays as the slower, cautious bound.
     */
    public record ProviderWakeMeasurement(int minSeconds, int maxSeconds, int runs, String measuredAt,
                                          String conditions) {
    }

    /** Whether this app's own baked-in engine satisfies the target's requirement (null = any). */
    public boolean engineMatches(String appEngineExternalName) {
        return requiresEngine == null || requiresEngine.equals(appEngineExternalName);
    }
}
