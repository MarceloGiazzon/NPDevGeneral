# Plugin sandbox: what is contained, on which OS

A `plugin:java-source` or `plugin:java-controller` capability runs author-supplied Java inside your app.
This page says what NPDev does to contain that code, what each operating system actually enforces, and
what is **not** contained. Each statement names the class or test that backs it. If a statement here
and the code disagree, the code wins and this page is a bug.

**Recommendation: run production on Linux or in a Docker Linux container.** Linux is the only platform
with an OS-level network and filesystem sandbox. On Windows and macOS the containment is weaker; see the
table below.

## Not everything that runs author code is a plugin

Everything below describes `plugin:java-source` and `plugin:java-controller` only. A **flow's trusted
class** (`untrustedExtensionEntrypoint` on a flow: the Java class the browser-AI relay writes in
`relay.codeFromBrowserAi = all`, and the procedures of WmsOffice) is **not** a plugin. It is compiled
into the app and runs **in the app's own JVM**:

- **No process isolation.** No child process, no restricted classpath or class loader, no timeout, no
  memory or CPU ceiling, and no OS network or filesystem block, on any operating system. A loop that never
  ends or a huge allocation in such a class hangs the request thread or the whole app (review item F2,
  left to the rung-4 plan).
- **Two admission checks only:** the generation-time source policy (`TrustedJavaSourcePolicy`,
  `TrustedJavaSourcePolicyVisitor`; a name-based denylist) and the same constant-pool bytecode gate plugins
  get, run at boot over `npdev/plugin-bytecode/trusted-owned-classes.txt` (`PluginBytecodeBootGate`). A class
  the gate refuses stops the app from starting (`B30:plugin_bytecode_violation:`).
- **Default-ON is not available.** Turning the browser-AI code relay on by default needs all three of:
  Linux, a *required* OS sandbox (a mode that refuses to boot instead of degrading; not built), and rung 4
  (`implementation: code` running on the plugin pool above, P4-T5; not built). Until then the setting stays
  `never` unless a person turns it on for their own machine (owner decision D14, closed as reviewed
  2026-12-10; `ledger/boundaries/B30.yml`).

## Threat model

The design defends against **a trusted author's mistake or a hostile input to that author's plugin**:
a runaway loop, a memory leak, an accidental `System.exit`, an unintended file or network call. It does
**not** defend against an author who deliberately tries to escape. The worker process runs as the same OS
user as the app, with no container or VM around it
(`docs/architecture/PLUGIN_PROCESS_ISOLATION_DESIGN.md`, section 5). Mount only plugin code whose source
you trust; the checks below look for escapes, they do not review business logic.

## The layers

| # | Layer | What it does | Backed by |
|---|---|---|---|
| 1 | Generation-time admission | Refuses to emit plugin source that references an escape (file and network IO, `Runtime`/`Process`, reflection, `Class`/`ClassLoader`, threads, executors, scripting, JVM internals, `System.exit`/`getenv`/`getProperty`). | `PluginJavaSourcePolicy` (generator) |
| 2 | Boot-time admission | Scans the compiled bytecode of every plugin class and its `$` siblings against the same denylist; a violation stops the app with exit code 4 and `B30:plugin_bytecode_violation:`. | `PluginBytecodeBootGate`, `UntrustedExtensionBytecodeInspector`; tests `PluginBytecodeBootGateTest`, `UntrustedExtensionBytecodeInspectorTest` |
| 3 | Separate OS process | Every call runs in a pooled child JVM, not on a host thread. A crash or `System.exit` in the child cannot take down the app. | `PluginIpcChildProcessPool`, `PluginIpcChildProcess`; tests `PluginIpcChildProcessPoolRealPluginTest`, `PluginIpcChildProcessTest` |
| 4 | Restricted classpath | The child gets only the classpath entries it needs to start (the IPC main class, kernel API types, Jackson, the app's compiled output, and Spring web annotations only when a controller mount exists), not the host's full classpath. | `PluginChildClasspath`; test `PluginChildClasspathTest` |
| 5 | Class-loader denylist | The child loads the plugin through a loader that refuses the same escape classes at run time (closing the case where a class name is built at run time and never appears in bytecode), and refuses any `com.npdev.generated.*` or `com.finalexec.*` class outside `com.npdev.generated.plugin.`. | `PluginRestrictedClassLoader`; test `PluginRestrictedClassLoaderTest` |
| 6 | Memory and CPU ceiling | The OS caps the child's memory and CPU (Windows and Linux only, see below). | `PluginProcessResourceLimiter`; tests `PluginIpcChildProcessWindowsResourceLimitTest`, `PluginIpcChildProcessLinuxResourceLimitTest` |
| 7 | OS network and filesystem sandbox | The child gets no network (loopback only), its own PID namespace (the host's processes are not visible) and a read-only filesystem that holds only an allowlist: its JDK, its classpath entries and its argfile. The app's `secrets/`, `data/` and `_ops/` do not exist for it. **Linux only; needs `bubblewrap`.** | `PluginBwrapSandbox`, `PluginSandboxPaths`, composed in `PluginLinuxCgroupResourceLimiter.wrapCommand`; tests `PluginLinuxSandboxProofTest`, `PluginBwrapSandboxTest` |
| 8 | Wall-clock timeout | The call fails if it runs too long. This is the only limit on every OS, including where layers 6 and 7 are unavailable. Two bounds: the engine's soft timeout fails the call to the caller, and the pool's HARD deadline kills the worker process (a thread blocked on the child's pipe cannot be interrupted, so before 2026-12-10 a plugin's `while (true)` held a worker and a host thread forever). | `PluginIpcCapabilityHandler` (`npdev.runtime.plugin-java-source-timeout-ms`, default 5000); `PluginIpcChildProcessPool` (`npdev.runtime.plugin-ipc-pool.invoke-timeout-ms`, default 30000) |

## What each OS enforces

| | Linux | Windows | macOS |
|---|---|---|---|
| Layers 1 to 5 and 8 | yes | yes | yes |
| Memory and CPU ceiling (6) | yes, if cgroup v2 is usable | yes, via a Job Object | **no** |
| Network and filesystem sandbox (7) | yes, if `bubblewrap` is installed and unprivileged user namespaces are allowed (checked at boot, from inside the sandbox) | **no** | **no** |

How each cell is decided in code:

- **Selection.** `PluginProcessResourceLimiter.Holder.detect()` picks the Windows limiter when `os.name`
  contains `win`, the Linux limiter when it contains `linux`, and a no-op limiter otherwise. That is why
  macOS has no ceiling. Any probe failure degrades to the no-op limiter; it never stops the app.
- **Linux ceiling.** `systemd-run --user --scope` with `MemoryMax=`, `MemorySwapMax=0` and `CPUQuota=`.
  Where that is not usable, the limiter writes `memory.max`, `memory.swap.max` and `cpu.max` into a cgroup
  that is a sibling of the JVM's own (`PluginLinuxCgroupResourceLimiter`). The swap cap matters: without it
  the kernel swaps instead of killing a runaway child. Live-fired by
  `PluginIpcChildProcessLinuxResourceLimitTest`, which asserts both that a well-behaved plugin completes
  and that a runaway one is killed.
- **Linux sandbox.** `bwrap` runs the child with its own network namespace (loopback only), its own PID
  namespace, a read-only root, and nothing mounted except the system directories and an allowlist
  (`PluginSandboxPaths`: the JDK, each classpath entry, the argfile), with `--die-with-parent` so the child dies
  with the app. It composes with the ceiling as `systemd-run --scope <ceilings> -- bwrap <isolation> -- java ...`,
  and each half works without the other. `networkFilesystemSandboxActive` is true when the sandbox switch is on
  **and** a startup probe, run *inside* the sandbox, saw a read-only root, no home directory and no network
  interface but loopback (`PluginBwrapSandbox.probeBinary`). A host without `bubblewrap` (`apt install
  bubblewrap`), with user namespaces disabled, or with an AppArmor policy restricting them, logs a WARNING that
  names the cause and runs without the sandbox. It is not, and cannot be, `systemd-run --property=PrivateNetwork=`:
  a scope unit rejects that at launch, and a service unit ignores it silently where unprivileged user namespaces are
  restricted (measured on a GitHub-hosted runner, `.github/workflows/linux-sandbox-proof.yml`, `ledger/items/SEC-10.yml`).
- **Sandbox mode: `off`, `auto`, `required`.** `npdev.runtime.plugin-ipc-pool.sandbox` says what the host does when
  the sandbox (and, for `required`, the ceilings) cannot be had. `off` applies no sandbox. `auto` applies it where the
  boot probe proves it and otherwise degrades with a WARNING, as before. `required` fails closed: the app refuses to
  boot with `B30:plugin_sandbox_required_unavailable` unless bubblewrap, a ceiling mechanism (`systemd-run --user
  --scope`, or a writable delegated cgroup) and both ceiling properties are all present, and the message names each
  missing piece. Unset means `auto`, and `required` in the `prod` profile, which also refuses `off` and `auto`
  (`B30:plugin_sandbox_not_required_in_prod`). Any other value, including the old `on`, refuses the boot
  (`B30:plugin_sandbox_mode_invalid`). `PluginSandboxBootGate` decides; `PluginIpcChildProcess.spawn` repeats the check
  so a child is never started unwrapped under `required`. The gate runs only when the app mounts plugin code, so an
  app without it is never blocked. **A `prod` Docker app that mounts plugin code therefore refuses to boot** until a
  container sandbox exists (rung 4, slice S7): a container normally has neither `systemd-run --user` nor the user
  namespaces bubblewrap needs. Run such an app on a Linux host or VM, or leave the plugin mount out of the model.
- **Windows ceiling.** A Job Object with `JOB_OBJECT_LIMIT_PROCESS_MEMORY`, a hard CPU-rate cap, and
  `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` so the child dies with the host
  (`PluginWindowsJobObjectResourceLimiter`). Live-fired by `PluginIpcChildProcessWindowsResourceLimitTest`.
  Windows has no equivalent of the Linux network and filesystem sandbox, so a Windows child's containment
  rests on layers 1 to 5 and the Job Object.
- **The Linux sandbox is proven by CI, not by reading.** Job `java-proof` of
  `.github/workflows/linux-sandbox-proof.yml` runs `PluginLinuxSandboxProofTest` with `NPDEV_REQUIRE_OS_SANDBOX=1` on a
  hosted Ubuntu runner. A probe program that tries the network, the filesystem, a host secret file and the host's
  `/proc/<pid>/environ` succeeds at all four without the wrapper (the positive control) and is refused at all four
  inside it; a real plugin child completes a real IPC invocation inside the sandbox; and a sandboxed child dies when
  its parent is killed. A host that cannot isolate makes that job red (locally the same tests skip), and a final step
  fails the job if any proof test was skipped or did not execute. Not measured: Docker, where bubblewrap needs
  user namespaces that default container profiles usually block -- the boot log line tells which one you got.

What is active on a given host is logged once at boot: `plugin containment: classpath-restricted (N
entries) + classloader-denylist + os-sandbox(linux) [sandbox=auto]` or `os-sandbox(unavailable on this platform)`
(`PluginContainmentTierLog`; the bracket is the configured mode). Read that line instead of assuming. When no ceiling mechanism exists the
limiter logs a loud warning at boot and falls back to the timeout alone (`PluginNoOpResourceLimiter`).

## Configuration

| Property | Code default | Shipped in `application.properties` | Meaning |
|---|---|---|---|
| `npdev.runtime.plugin-ipc-pool.memory-limit-mb` | 0 (no ceiling) | 512 | Per-child memory ceiling |
| `npdev.runtime.plugin-ipc-pool.cpu-rate-percent` | 0 (no ceiling) | 50 | Per-child CPU cap |
| `npdev.runtime.plugin-ipc-pool.sandbox` | unset = `auto` (`required` in the `prod` profile) | not set; `application-prod.properties` sets `required` | `off`, `auto` or `required` (layer 7 and, for `required`, the ceilings); anything else, including the old `on`, refuses the boot |
| `npdev.runtime.plugin-ipc-pool.size` | 2 | not set | Warm worker count |
| `npdev.runtime.plugin-ipc-pool.max-invocations-per-worker` | 200 | not set | Worker is replaced after this many calls |
| `npdev.runtime.plugin-ipc-pool.idle-timeout-ms` | 600000 | not set | Idle worker is recycled |
| `npdev.runtime.plugin-ipc-pool.invoke-timeout-ms` | 30000 | not set | HARD cap on one invocation: the worker is killed, the call fails `PLUGIN_EXECUTION_TIMEOUT`, the pool replaces the worker. Must be above 0 |
| `npdev.runtime.plugin-ipc-pool.acquire-timeout-ms` | 5000 | not set | How long a call waits for an idle worker before failing fast with `PLUGIN_POOL_EXHAUSTED` (kind TRANSIENT: nothing ran). Must be above 0 |

Source: `NpdevPluginConfig` (defaults) and `NPDevRuntimeHost/src/main/resources/application.properties`
(shipped values). A generated app therefore gets 512 MB and 50 percent unless you override them; a bare
`runtimehost-core` embedding gets no ceiling.

## What a plugin can and cannot do

- **Cannot call back into the host.** A `callback` frame from the child is answered with
  `JAVA_SOURCE_CALLBACK_NOT_SUPPORTED` (`PluginIpcCapabilityHandler.rejectCallback`). A plugin sees only
  its own request data and has no database handle or Spring context.
- **Arguments and results must be JSON-safe.** They cross a process boundary as JSON
  (`PluginIpcFrameCodec`, `PluginIpcJsonSafeValues`; tests `PluginIpcFrameCodecTest`,
  `PluginIpcJsonSafeValuesTest`).
- **A controller mount is not a live Spring bean.** The reserved `com.npdev.generated.plugin.*` package is
  excluded from component scanning, and each request to its `basePath` is serialized and run in the same
  worker pool (`PluginControllerProxyHandler`, `ManifestDrivenJavaControllerPluginHandler`).
  `plugin:java-controller` signatures are limited to `@PathVariable`, `@RequestParam` and `@RequestBody`
  parameters; anything else is refused at generation time. The generator prints a warning naming each
  mounted controller (`RuntimeApiEmitter.emitJavaControllerMounts`, test
  `RuntimeApiEmitterPluginControllerWarningTest`).

## What is not contained

These are permanent limits, not TODOs (`docs/ACCEPTED_BOUNDARIES.md`, B30):

- **Static analysis is the only admission gate.** A class elsewhere on the app classpath that performs a
  forbidden action on a plugin's behalf is invisible to a constant-pool scan
  (`PluginBytecodeBootGate` class comment).
- **A busy loop inside the ceilings is bounded, then killed.** A plugin that spins without exceeding the
  memory or CPU cap runs until the pool's hard deadline (`invoke-timeout-ms`, 30 s by default), when its worker
  process is killed and replaced. Until then it occupies one of the pool's workers, so a few such calls can exhaust
  the pool; callers then fail fast with `PLUGIN_POOL_EXHAUSTED` after `acquire-timeout-ms` instead of queueing forever.
  A frame larger than 16 MiB, in either direction, is refused before it is read (`PLUGIN_IPC_FRAME_TOO_LARGE`) and
  the worker that sent it is killed. Java conversion hooks run on the same pool, one batch of 500 rows per call, so a
  batch has to finish within `invoke-timeout-ms` or its worker is killed and the migration fails.
- **The worker has the app's OS user.** Where layer 7 is off, nothing at the OS level stops it reading
  what that user can read.
- **macOS has no OS-level ceiling at all.**

## Declaring and testing one

1. Declare a custom capability with the adapter on it:
   `{"name": "adminTools", "adapter": "plugin:java-controller"}`, or
   `"adapter": "plugin:java-source"` for a capability a flow calls. Working examples:
   `NPDevSamples/probes/p7-plugin-controller` (controller) and `NPDevSamples/probes/lib-probe`
   (java-source).
2. Put the source under `Input/capabilities/<name>/src/main/java/` with a `capability.plugin.json`, in the
   package the sample shows (controllers must live under `com.npdev.generated.plugin.`).
3. Generate. An escape in the source is refused at generation time with the policy's message.
4. Boot and read the `plugin containment:` log line to see which layers this host really has.
5. To check the ceiling on Linux from a Windows machine, run
   `scripts/quality/run-linux-plugin-resource-proof.ps1`; for a mounted controller end to end, run
   `scripts/proofs/run-r10-plugin-controller-proof.py`. The OS sandbox itself is proven on every push to `main` by
   `.github/workflows/linux-sandbox-proof.yml`.
