package com.finalexec.npdev.service.pluginipc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.CapabilityAdapter;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Rung 4 / S3.2: the fixed {@code handlerClassName} a pooled worker uses to run a FLOW'S trusted-source code in the child
 * process -- the sibling of {@link ManifestDrivenJavaSourcePluginHandler}, same shape (a {@link CapabilityAdapter} with a
 * public {@code (PluginIpcCallbackClient)} constructor, the one {@link PluginIpcChildProcessMain} can instantiate).
 *
 * <p>What the author's class sees is NOT the app's real procedure context (that lives in the host, over the database): it is
 * a {@link Proxy} of the generated context interface whose only power is the host. {@code tenantId()}/{@code actorId()} are a
 * snapshot the host sent in {@code args[0]}; {@code saveMany} is a {@code flow-ctx.saveMany} callback the host validates and
 * runs; every other method is refused. So the author's code can only change data through a call the host can see, count and
 * refuse -- the sandbox around this process (bubblewrap, ceilings) takes away every other way.</p>
 *
 * <p>Wire contract: the call's {@code capability} selects the {@code flow-code-refs.json} entry; {@code args[0]} is
 * {@code {tenantId, actorId}}. Nothing the child could say about tenant or actor is ever trusted by the host -- the host
 * serves the callbacks from its own session.</p>
 *
 * <p>Failures are RESULTS, never exceptions that would end the worker loop: the author's own exception, a value that cannot
 * cross the wire, a missing/invalid manifest entry, a class that cannot be loaded. The host decides retry/permanent from
 * whether a side effect already happened (S3.3).</p>
 */
public final class ManifestDrivenFlowCodeHandler implements CapabilityAdapter {

    public static final String ADAPTER_ID = "flow-code";
    /** The {@code capability} of every callback this handler sends; the operation is the context method name. */
    public static final String CALLBACK_CAPABILITY = "flow-ctx";

    public static final String REF_NOT_FOUND = "FLOW_CODE_REF_NOT_FOUND";
    public static final String MANIFEST_INVALID = "FLOW_CODE_MANIFEST_INVALID";
    public static final String SNAPSHOT_INVALID = "FLOW_CODE_SNAPSHOT_INVALID";
    public static final String DISPATCH_ERROR = "FLOW_CODE_DISPATCH_ERROR";
    public static final String FAILED = "FLOW_CODE_FAILED";
    public static final String RESULT_INVALID = "FLOW_CODE_RESULT_INVALID";
    public static final String VALUE_NOT_WIRE_SAFE = "FLOW_CODE_VALUE_NOT_WIRE_SAFE";

    private final PluginIpcCallbackClient callbackClient;

    public ManifestDrivenFlowCodeHandler(PluginIpcCallbackClient callbackClient) {
        this.callbackClient = callbackClient;
    }

    @Override
    public String adapterId() {
        return ADAPTER_ID;
    }

    @Override
    public String capability() {
        return "*";
    }

    @Override
    public CapabilityResult invoke(CapabilityCall call, Map<String, Object> contextState) {
        FlowCodeRefManifest manifest;
        try {
            manifest = new FlowCodeRefManifestLoader(new ObjectMapper()).load();
        } catch (RuntimeException exception) {
            return failure(MANIFEST_INVALID, exception.getMessage(), Map.of("capability", String.valueOf(call.capability())));
        }
        FlowCodeRefManifest.Entry entry = manifest.entryForCapability(call.capability()).orElse(null);
        if (entry == null) {
            return failure(REF_NOT_FOUND, "No flow-code-refs.json entry for capability " + call.capability(),
                    Map.of("capability", String.valueOf(call.capability())));
        }
        Snapshot snapshot = Snapshot.of(call.args());
        if (snapshot == null) {
            return failure(SNAPSHOT_INVALID, "A flow-code call carries {tenantId, actorId} as its first argument",
                    Map.of("capability", call.capability()));
        }
        try {
            // Rung 4 / S3.2: the author's class and its context interface are let through by exact name only; see
            // PluginRestrictedClassLoader. This handler's own reflection below is host code on the normal loader.
            PluginRestrictedClassLoader loader =
                    new PluginRestrictedClassLoader(getClass().getClassLoader(), entry.allowedClasses());
            Class<?> contextType = Class.forName(entry.contextInterface(), false, loader);
            Class<?> authorClass = Class.forName(entry.className(), true, loader);
            Method method = resolveMethod(authorClass, entry.method(), contextType);
            var constructor = authorClass.getDeclaredConstructor();
            // In-process, the generated registry calls the author's class from its own package, so a package-private class
            // or method has always worked; keep that working from here.
            constructor.setAccessible(true);
            method.setAccessible(true);
            Object target = constructor.newInstance();
            Object context = Proxy.newProxyInstance(
                    contextType.getClassLoader(), new Class<?>[] {contextType}, new ContextBridge(snapshot, callbackClient));
            Object output = method.invoke(target, context);
            if (output != null && !(output instanceof Map<?, ?>)) {
                return failure(RESULT_INVALID, entry.className() + "." + entry.method() + " must return a Map, returned "
                        + output.getClass().getName(), Map.of("capability", call.capability()));
            }
            Object safe = PluginIpcJsonSafeValues.sanitizeForWire(output == null ? Map.of() : output);
            PluginIpcJsonSafeValues.requireJsonSafe("flow-code.result", safe);
            return CapabilityResult.success(safe);
        } catch (InvocationTargetException exception) {
            return authorFailure(exception.getCause() == null ? exception : exception.getCause());
        } catch (PluginIpcJsonSafeValues.NotJsonSafeException exception) {
            return failure(VALUE_NOT_WIRE_SAFE, exception.getMessage(), Map.of("capability", call.capability()));
        } catch (ReflectiveOperationException | LinkageError exception) {
            return failure(DISPATCH_ERROR, String.valueOf(exception.getMessage()),
                    Map.of("capability", call.capability(), "exceptionType", exception.getClass().getName()));
        }
    }

    private static Method resolveMethod(Class<?> authorClass, String name, Class<?> contextType) throws NoSuchMethodException {
        try {
            return authorClass.getDeclaredMethod(name, contextType);
        } catch (NoSuchMethodException notDeclaredHere) {
            return authorClass.getMethod(name, contextType);
        }
    }

    private static CapabilityResult authorFailure(Throwable cause) {
        for (Throwable link = cause; link != null; link = link.getCause() == link ? null : link.getCause()) {
            if (link instanceof PluginIpcJsonSafeValues.NotJsonSafeException notWireSafe) {
                return failure(VALUE_NOT_WIRE_SAFE, notWireSafe.getMessage(), Map.of());
            }
        }
        // A capability error needs a non-blank message, and an author exception may have none (null, "" or blanks): the class
        // name stands in, and the host-side FlowCodeOutcome turns "message == class name" back into the empty message the
        // in-process path reports.
        return failure(FAILED, cause.getMessage(), Map.of("exceptionType", cause.getClass().getName()),
                cause.getClass().getName());
    }

    private static CapabilityResult failure(String code, String message, Map<String, Object> details) {
        return failure(code, message, details, code);
    }

    private static CapabilityResult failure(String code, String message, Map<String, Object> details, String whenBlank) {
        return CapabilityResult.failure(code, message == null || message.isBlank() ? whenBlank : message,
                CapabilityErrorKind.PERMANENT, details);
    }

    /** What the host sent about who is running: a snapshot, never an authority the child can change. */
    private record Snapshot(String tenantId, String actorId) {

        static Snapshot of(List<Object> args) {
            if (args == null || args.isEmpty() || !(args.get(0) instanceof Map<?, ?> map)) {
                return null;
            }
            return new Snapshot(text(map.get("tenantId")), text(map.get("actorId")));
        }

        private static String text(Object value) {
            return value == null ? null : String.valueOf(value);
        }
    }

    /**
     * The whole of the author's context: two snapshot reads and ONE call into the host. A method this does not know is
     * refused rather than guessed at -- a future context method needs its own callback on the host side first.
     */
    private static final class ContextBridge implements InvocationHandler {

        private final Snapshot snapshot;
        private final PluginIpcCallbackClient callbackClient;

        private ContextBridge(Snapshot snapshot, PluginIpcCallbackClient callbackClient) {
            this.snapshot = snapshot;
            this.callbackClient = callbackClient;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            int arity = args == null ? 0 : args.length;
            if (method.getDeclaringClass() == Object.class) {
                return switch (name) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> "FlowCodeContext";
                };
            }
            if (name.equals("tenantId") && arity == 0) {
                return snapshot.tenantId();
            }
            if (name.equals("actorId") && arity == 0) {
                return snapshot.actorId();
            }
            if (name.equals("saveMany") && arity == 2) {
                return saveMany(args[0], args[1]);
            }
            throw new UnsupportedOperationException("The flow context has no method " + name + "/" + arity
                    + " in a sandboxed flow (rung 4): it is not a callback the host serves");
        }

        private List<Map<String, Object>> saveMany(Object concept, Object records) {
            List<Object> callbackArgs = new ArrayList<>(Arrays.asList(concept, records));
            CapabilityResult result = callbackClient.callBack(CALLBACK_CAPABILITY, "saveMany", callbackArgs);
            if (!result.ok()) {
                // The in-process context throws when the gateway refuses a record; the author sees the same shape here.
                throw new IllegalStateException("flow-ctx.saveMany was refused by the host: ["
                        + result.error().code() + "] " + result.error().message());
            }
            if (result.value() == null) {
                return List.of();
            }
            if (!(result.value() instanceof List<?> saved)) {
                throw new IllegalStateException("flow-ctx.saveMany answered with " + result.value().getClass().getName()
                        + " instead of a list");
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) saved;
            return List.copyOf(rows);
        }
    }
}
