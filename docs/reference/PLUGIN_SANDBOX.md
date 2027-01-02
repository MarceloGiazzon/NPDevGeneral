# Plugin sandbox: what is contained, on which OS

A `plugin:java-source` or `plugin:java-controller` capability runs author-supplied Java inside your app.
This page says what NPDev does to contain that code, what each operating system actually enforces, and
what is **not** contained. Each statement names the class or test that backs it. If a statement here
and the code disagree, the code wins and this page is a bug.

**Recommendation: run production on Linux or in a Docker Linux container.** Linux is the only platform
with an OS-level network and filesystem sandbox. On Windows and macOS the containment is weaker; see the
table below.

## A flow's trusted class is not a plugin, but it can use the same sandbox

Everything in the layer table below describes `plugin:java-source` and `plugin:java-controller` mounts. A
**flow's trusted class** (`untrustedExtensionEntrypoint` on a flow: the Java class the browser-AI relay writes in
`relay.codeFromBrowserAi = java` or `all`, and the procedures of WmsOffice) is a different mount: it is compiled into the app
and, since rung 4 (`ledger/items/REG-385.yml`), runs ONLY in a worker of the same pool: a pooled worker process, where
layers 3, 4, 6, 7 and 8 below apply to it exactly as to a plugin (separate process, restricted classpath, memory and CPU
ceilings, OS sandbox where the pool has one, hard deadline). **There is no in-process mode.** Nothing in the app's own JVM
references the class (the generated registry holds its name as data in `flow-code-refs.json`), so the host never links,
loads or runs it; with no worker host an action call fails closed (`GENERATED_ACTION_FLOW_CODE_HOST_MISSING`) and an app
that declares flow code but has no worker pool does not boot (`B30:flow_code_pool_missing`).

- **The old selector is retired.** `npdev.runtime.flow-code.isolation` used to choose `off|child`. Unset and `child` still
  boot (and mean the same thing); a stale `off` refuses the boot by name (`B30:flow_code_in_process_removed`) rather than
  being ignored, and any other value refuses it too (`B30:flow_code_isolation_mode_invalid`).
- **The worker inherits the pool's sandbox rule.** The flow classes use the same pool, so under `prod` the pool's own
  gate (`required`, see below) decides whether the host can boot at all: a `prod` app with flow code on a host
  without bubblewrap and the ceilings refuses with `B30:plugin_sandbox_required_unavailable`, it does not degrade.
  On Windows the worker has no OS sandbox: the class is contained by the process boundary, the restricted classpath and
  the Job Object ceilings only.
- **The class can change data only through the host.** The author's context is a proxy: `tenantId()` and
  `actorId()` are a snapshot sent with the call, and `saveMany(concept, records)` is a callback the host serves
  (`FlowContextCallbackHandler`). The host counts the callbacks of one run
  (`npdev.runtime.flow-code.max-callbacks-per-invocation`, default 1000), the records they carry
  (`npdev.runtime.flow-code.max-records-per-invocation`, default 10000, summed over the run; a call that would pass it is
  refused whole, before the store, as `FLOW_CTX_RECORD_LIMIT`) and checks the concept against the flow's
  `affectedConcepts` (`npdev.runtime.flow-code.concept-allowlist=enforce|warn`, default `enforce`: a save outside the list is
  refused before it reaches the store, as `FLOW_CTX_CONCEPT_NOT_ALLOWED`; `warn` logs and serves it). The list is the flow's
  `metadata.affectedConcepts` (comma separated; `sideEffectConcept` counts too); a flow that declares neither gets one name
  derived from its id, which is rarely the concept the class writes, so DECLARE it. Anything else the class tries on the context
  is refused. A concept the model does not declare is refused by the JDBC store a real app runs on (read in the code, not
  covered by a test of its own), not created.
- **The write is judged as the caller, not as a generic user.** The tenant is the bridge's own; the class cannot choose
  it. The roles are the ones the kernel recorded for the caller (`actorRoles` in the flow state): a write rule such as
  `$user.roles.contains('CURATOR')` refuses a caller without the role and serves one with it, and an actor rule refuses a
  stranger. Before S4 the generated adapter gave every flow-class write the role `USER`, so such a rule refused everyone
  (`FlowCodeWriteRulesTest`, a real worker over a real concept gateway; the generator test
  `UntrustedExtensionEmitterGeneratedActionTest` pins the roles reaching the gateway).
- **The worker does not see the host's secrets.** Its environment is the pool's allowlist (`PluginIpcChildProcess`), not
  the host's: a flow class that dumps `System.getenv()` returns no variable outside it (`FlowCodeChildEnvironmentTest`).
- **A failure after a save is never retried.** A worker that dies or runs away before the flow wrote anything fails
  as TRANSIENT (`details.retrySafe`), so the kernel may retry it. After one save the same failure is reported PERMANENT
  with `partialEffects` set, because a retry could write twice (`FlowCodeHost`; test `FlowCodeHostTest`).
- **Layer 5 is weaker for flow code than it looks.** `PluginRestrictedClassLoader` refuses a denylisted class only
  when it is asked for that name, and then lets its parent define the class; what the author's class references
  afterwards resolves in the app loader, unrestricted (verified, REG-385 S3.2). For flow code the OS sandbox (layer 7)
  and the two admission checks are the real walls, not the loader. S4 tried the alternative -- a loader that defines the class
  itself, so every reference resolves through the denylist (JDK 17: `new File(..)` then fails with
  `NoClassDefFoundError: java/io/File`; string concatenation, anonymous classes, enum and string switches kept working with no
  exemption for the invokedynamic descriptor types) -- and did not wire it: it only re-checks what the two admission checks
  already refuse (every reflective route -- `Class`, `ClassLoader`, `java.lang.reflect`, `MethodHandle*`, `ServiceLoader` --
  is on the same denylist), libraries resolve in the app loader anyway, and it turns the manifest's class list into a
  link-time contract (a nested record asked for its enclosing class, which was refused as unlisted). The limit is pinned by
  `PluginRestrictedClassLoaderFlowCodeTest`, which fails on purpose if someone hardens the loader.
- **Two admission checks apply:** the generation-time source policy (`PluginJavaSourcePolicy` in its flow-class mode, the
  same list of usable classes plugins get -- see "What extension Java may use" -- plus the reflective roots -- `getClass()`
  and every method that obtains a Class or ClassLoader, class literals, the `Class` type, handles and proxies -- no `package`
  line, and a class named as the flow's `className`) and the same constant-pool bytecode gate plugins get, run
  at boot over `npdev/plugin-bytecode/trusted-owned-classes.txt` (`PluginBytecodeBootGate`). A class the gate refuses
  stops the app from starting (`B30:plugin_bytecode_violation:`).
- **Tested on a real Linux sandbox, in CI.** `PluginLinuxFlowCodeSandboxProofTest` runs a real flow class that tries
  the network, a host secret and three writes: it must succeed at all of them with the sandbox off (the positive
  control) and be refused at all of them under `required`. CI job `java-proof` runs it with the S1 proof tests, and
  its final step fails the job if the test was skipped or did not execute.
- **Tested on a booted app, as the caller.** `NPDevSamples/flow-class-write-proof` boots a real app with the flow class in the
  worker (`pwsh scripts/quality/run-behavior-probes.ps1 -SampleId flow-class-write-proof`, cadence
  entry `flow-class-write-child-probe`, about 2 minutes) and checks over REST that a caller without the concept's write role
  is refused and nothing is stored, that a caller with it is served, and that the refused caller cannot overwrite the stored
  row. It runs under `gradlew bootRun`, which found what the unit tests could not: in an exploded classpath (`bootRun`, an
  IDE) the app's resources are a directory of their own, the worker's classpath filter dropped it, and the worker answered
  `FLOW_CODE_REF_NOT_FOUND`. `PluginChildClasspath` now keeps the directory that holds `flow-code-refs.json`
  (`PluginChildClasspathTest`); a packaged jar never had the problem. A flow bound to a class is reached only through
  `/generated/procedures/<Flow>`: `/api/flows/<Flow>/execute` runs the flow's placeholder step instead (`ledger/items/REG-387.yml`).
- **The browser-AI code relay's default is decided per machine, by a real probe (owner decision D-R4-9; D-R4-10 superseded 2026-12-10).** The
  per-machine setting `relay.codeFromBrowserAi` (`npdev ai relay code-mode`) has four values: `never`, `pages` (page
  scripts), `java` (a Java class for a flow, no page script) and `all`. When NOTHING is set, the relay asks bubblewrap
  the same question the app asks at boot (`PluginBwrapSandbox.probeBinary`: inside the sandbox is the root read-only, is
  `/home` absent, is loopback the only network interface; twin-pair rule `relay-bwrap-probe-twin`) and the default is
  `all` only if the probe ran and passed, `never` on Windows, macOS, a Linux without bubblewrap or with unprivileged user
  namespaces restricted, and whenever the probe times out or cannot run. The owner chose `all` (2026-12-10) over `java`, which
  supersedes D-R4-10: the probe proves the Java worker is contained, NOT a page script (it runs in the visitor's browser), and a
  page script is still described in words and needs its two confirmations; `java` stays available as an explicit setting. A value
  that is set but wrong, and a settings file that exists but cannot be read, are `never`. What the probe does NOT prove: that the memory/CPU ceilings exist (`systemd-run --scope` is not probed) -- a
  dev app runs with `sandbox=auto`, which degrades with a WARNING, while `prod` requires all of it and refuses to boot
  otherwise. The class's confirmation text says so on a machine where the probe did not pass ("use it only in test apps").
  Not run on a real Linux machine yet: the probe's logic is unit-tested with a stubbed process, and the Java side it mirrors
  is proven by CI job `java-proof` (owner decision D14, closed as reviewed 2026-12-10; `ledger/boundaries/B30.yml`).

## Threat model

The design defends against **a trusted author's mistake or a hostile input to that author's plugin**:
a runaway loop, a memory leak, an accidental `System.exit`, an unintended file or network call. It does
**not** defend against an author who deliberately tries to escape. The worker process runs as the same OS
user as the app, with no container or VM around it
(`docs/architecture/PLUGIN_PROCESS_ISOLATION_DESIGN.md`, section 5). Mount only plugin code whose source
you trust; the checks below look for escapes, they do not review business logic.

## What extension Java may use

One list, for every kind of extension (`plugin:java-source`, `plugin:java-controller`, conversion hooks, flow classes). It
is `ExtensionAllowList` in the kernel, read by both admission checks. It names classes, not packages: what is not on it is
refused at generation and again at boot, with the class and what to use instead in the message.

| Area | Usable |
|---|---|
| Your own code | every `.java` of the same source folder (one top-level class per file, package = folder) |
| `java.lang` | `Object`, `String`, `StringBuilder`, the wrapper types, `Math`, `Enum`, `Record`, `Iterable`, `Comparable`, exceptions and errors; of `System` only `out`, `err`, `currentTimeMillis`, `nanoTime`, `arraycopy`, `identityHashCode`, `lineSeparator` |
| Collections and values | `java.util` collections, `Optional`, `UUID`, `Base64`, `HexFormat`, `Date`, `Calendar`, `Locale`, `Currency`, `Properties`, `Random`, `StringJoiner`, `StringTokenizer`; `java.util.function`; `java.util.regex`; `java.util.concurrent.atomic` |
| Time, numbers, text | `java.time` (with `.format`, `.temporal` and the `.chrono` interfaces), `java.math`, `java.text`, `java.nio.charset` |
| In-memory streams | `ByteArrayInputStream`, `ByteArrayOutputStream`, `InputStream`, `OutputStream`, `IOException`, `UncheckedIOException` (no other class of `java.io`); on `System.out` / `err` only `print`, `println`, `printf`, `format` |
| XML | `org.w3c.dom` (core), `DocumentBuilderFactory.newInstance()`, `DocumentBuilder.parse(InputStream)` |
| Images | `ImageIO.read(InputStream)`; of a `BufferedImage`, `getWidth`, `getHeight`, `getRGB`, `getType` |
| Libraries | Guava only, and only `com.google.common.hash`, `base`, `collect`, `primitives`, `math` (the value classes) |
| Controllers only (`com.npdev.generated.plugin.*`) | the Spring mapping annotations, `ResponseEntity`, `HttpStatus`, `HttpHeaders`, `MediaType` |

Not usable, among others: lambdas and method references (write a loop or an anonymous class), `java.util.stream`,
reflection, files, network, processes, threads and executors, `Scanner`, `Formatter`, `Timer`, `ServiceLoader`,
`ResourceBundle`, `java.security`, `assert` and `native` methods.

**What an extension may not declare.** No annotation type (Spring reads annotations on annotations, so one of your own
could make a class a live part of the app), no `finalize()`, no class in a library's or the platform's package (it would
replace the library's class in the app's process) and, for a plugin, none in `com.npdev.generated.trusted`. A flow's
`className` may not start with `Generated` or `NPDev`. At boot the app also refuses an extension class that exists twice
on its classpath.

**XML.** An XML parser can read the files and addresses a document names. The worker process therefore replaces the parser
factory before it loads any extension (`PluginSafeDocumentBuilderFactory`): every DOCTYPE is refused, external access,
schemas and XInclude are off, and calls that would turn them on change nothing (test
`PluginSafeDocumentBuilderFactoryTest`, which also shows the JDK's own parser reading a file).

**Windows and macOS.** Nothing at the operating-system level stops extension Java from using the network or files
there. An app with extension Java is told so when it is generated (`B30:extension_java_without_os_sandbox`), by
`npdev dev` and by the Manager, and its boot log names the containment that is active. In production nothing changes:
such an app needs Linux.

A class is added to the list only after every method of it has been read for a way to a file, another machine, a
process, a thread, reflection or process-wide state.

## The layers

| # | Layer | What it does | Backed by |
|---|---|---|---|
| 1 | Generation-time admission | Refuses to emit extension source that names anything outside the list above. | `PluginJavaSourcePolicy` (generator); tests `PluginJavaSourcePolicyTest`, `PluginJavaSourcePolicyAllowListTest` |
| 2 | Boot-time admission | Scans the compiled bytecode of every extension class and its `$` siblings against the same list; a violation stops the app with exit code 4 and `B30:plugin_bytecode_violation:`. | `PluginBytecodeBootGate`, `UntrustedExtensionBytecodeInspector`; tests `PluginBytecodeBootGateTest`, `UntrustedExtensionAllowListTest`, `UntrustedExtensionCraftedClassTest` |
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
| `npdev.runtime.flow-code.isolation` | retired (no choice: always the worker) | not set | Unset or `child` boot; a stale `off` refuses the boot (`B30:flow_code_in_process_removed`), any other value too (`B30:flow_code_isolation_mode_invalid`) |
| `npdev.runtime.flow-code.max-callbacks-per-invocation` | 1000 | not set | Saves one flow run may make through the host |
| `npdev.runtime.flow-code.max-records-per-invocation` | 10000 | not set | Records one flow run may save in all (summed over its callbacks); a call that would pass it is refused whole |
| `npdev.runtime.flow-code.concept-allowlist` | `enforce` | not set | `enforce` refuses a save outside the flow's `affectedConcepts` (declared in the flow's metadata); `warn` logs and serves it. Anything else refuses the boot in `child` mode |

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

- **Static analysis is the only admission gate.** What a listed class does on an extension's behalf is invisible to a
  constant-pool scan, which is why a class is listed only after its methods have been read
  (`ExtensionAllowList`). It is not a sandbox.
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
3. Generate. Anything outside the list is refused at generation time, naming the class and what to use instead. The source
   is parsed, not type-checked, so a few uses are only seen at boot (a method of a `var` variable, a type a listed method
   returns).
4. Boot and read the `plugin containment:` log line to see which layers this host really has.
5. To check the ceiling on Linux from a Windows machine, run
   `scripts/quality/run-linux-plugin-resource-proof.ps1`; for a mounted controller end to end, run
   `scripts/proofs/run-r10-plugin-controller-proof.py`. The OS sandbox itself is proven on every push to `main` by
   `.github/workflows/linux-sandbox-proof.yml`.
