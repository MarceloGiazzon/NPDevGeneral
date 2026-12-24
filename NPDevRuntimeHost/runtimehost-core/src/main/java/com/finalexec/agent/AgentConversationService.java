package com.finalexec.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.kernel.ports.ExternalAiCapabilityContract;
import com.npdev.kernel.ports.ExternalAiChatTurn;
import com.npdev.kernel.ports.ExternalAiToolCall;
import com.npdev.kernel.ports.ExternalAiToolChatRequest;
import com.npdev.kernel.ports.ExternalAiToolChatResult;
import com.npdev.kernel.ports.ExternalAiToolSpec;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * AGENT-1 (A7.1): the channel-agnostic chat loop -- Telegram ({@link TelegramChannel}, this phase)
 * and WhatsApp (A10) both call {@link #handleText}/{@link #handleConfirmation}. Per-user memory
 * with idle reset, a bounded tool-calling round trip, and the confirm-before-write pause required
 * by {@code AgentAccessExposureAst#getConfirmWrites()} -- including placeholder tool results for
 * every OTHER call in the same assistant turn, since OpenAI/Anthropic reject a request that leaves
 * any {@code tool_use}/{@code tool_call} without a matching result.
 *
 * <p>The write waiting for Confirm is kept in {@link PendingActionStore} and survives a restart; the
 * conversation does not. A Confirm whose question is no longer in the conversation is carried out and
 * answered directly, without the assistant.
 */
public final class AgentConversationService {

    /** Who is talking: resolved from the link table before this service is called. */
    public record Speaker(String channel, String channelUserId, String tenantId, String username, Set<String> roles) {
        String key() {
            return channel + ":" + channelUserId;
        }
    }

    /** What the channel must send back. {@code confirmId != null} -> render Confirm/Cancel buttons
     *  carrying it. */
    public record Reply(String text, String confirmId) {
        static Reply text(String text) {
            return new Reply(text, null);
        }
    }

    /** What is stored for a write waiting for Confirm: names only, resolved again against the model. */
    private record ToolPayload(String tool, Map<String, Object> args, String callId, String callName) {
    }

    /** P8: a photo's assembled row, waiting for Confirm; not part of the LLM conversation. */
    private record PhotoPayload(String concept, Map<String, Object> draft) {
    }

    /** The tool call at the end of a speaker's conversation that still has no result. */
    private record Awaiting(String confirmId, ExternalAiToolCall call) {
    }

    /** Its own mapper, so an app's JSON settings cannot drop a null or round a decimal of a stored write. */
    private static final ObjectMapper STORED = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private static final Logger LOG = Logger.getLogger(AgentConversationService.class.getName());
    private static final String PHOTO_PREFIX = "ph-";

    private static final int MAX_TURNS_KEPT = 24;
    private static final int MAX_TOOL_ROUNDS = 6;
    private static final Duration IDLE_RESET = Duration.ofMinutes(30);
    private static final Duration PENDING_TTL = Duration.ofMinutes(10);

    private final Map<String, List<ExternalAiChatTurn>> history = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastSeen = new ConcurrentHashMap<>();
    private final Map<String, Awaiting> awaiting = new ConcurrentHashMap<>();
    private final PendingActionStore pending;

    private final Supplier<com.npdev.dsl.v1.compiled.CompiledModel> model;
    private final ExternalAiCapabilityContract ai;
    private final AgentApiExecutor executor;
    private final AgentLinkService links;
    private final ObjectMapper mapper;
    private final String vendorId;
    private final String modelId;
    private final String effort;

    public AgentConversationService(Supplier<com.npdev.dsl.v1.compiled.CompiledModel> model,
            ExternalAiCapabilityContract ai, AgentApiExecutor executor, AgentLinkService links, ObjectMapper mapper,
            String vendorId, String modelId) {
        this(model, ai, executor, links, mapper, vendorId, modelId, null);
    }

    /** AIP-3 (3.4a): {@code effort} is the assistant's (agentAccess.assistant.effort or its profile's); may be null. */
    public AgentConversationService(Supplier<com.npdev.dsl.v1.compiled.CompiledModel> model,
            ExternalAiCapabilityContract ai, AgentApiExecutor executor, AgentLinkService links, ObjectMapper mapper,
            String vendorId, String modelId, String effort) {
        this(model, ai, executor, links, mapper, vendorId, modelId, effort, new PendingActionStore(() -> null));
    }

    AgentConversationService(Supplier<com.npdev.dsl.v1.compiled.CompiledModel> model,
            ExternalAiCapabilityContract ai, AgentApiExecutor executor, AgentLinkService links, ObjectMapper mapper,
            String vendorId, String modelId, String effort, PendingActionStore pending) {
        this.pending = pending;
        this.effort = effort;
        this.model = model;
        this.ai = ai;
        this.executor = executor;
        this.links = links;
        this.mapper = mapper;
        this.vendorId = vendorId;
        this.modelId = modelId;
    }

    /** The app's language, read per reply so a model reload takes effect. */
    private ChatStrings strings() {
        return ChatStrings.forModel(model.get());
    }

    private ChatReadable readable(ChatStrings strings, AgentApiExecutor.Credentials credentials) {
        return new ChatReadable(model.get(), strings, executor, credentials, mapper);
    }

    public Reply handleText(Speaker speaker, String text) {
        if (text.equalsIgnoreCase("/reset")) {
            history.remove(speaker.key());
            awaiting.remove(speaker.key());
            return Reply.text(strings().t("chat.conversation.cleared", "Conversation cleared."));
        }
        resetIfIdle(speaker);
        List<ExternalAiChatTurn> turns = history.computeIfAbsent(speaker.key(), k -> new ArrayList<>());
        synchronized (turns) {
            Awaiting unanswered = awaiting.remove(speaker.key());
            if (unanswered != null) {
                // They typed instead of pressing a button: the vendor refuses a tool call left without a result.
                turns.add(ExternalAiChatTurn.toolResult(unanswered.call().id(), unanswered.call().name(),
                        "{\"status\":0,\"body\":\"Not run yet: the user has not pressed Confirm or Cancel.\"}"));
            }
            turns.add(ExternalAiChatTurn.user(text));
            return runLoop(speaker, turns);
        }
    }

    /** Called when the user presses Confirm (approved=true) or Cancel on a pending write. */
    public Reply handleConfirmation(Speaker speaker, String confirmId, boolean approved) {
        if (confirmId.startsWith(PHOTO_PREFIX)) {
            return confirmPhoto(speaker, confirmId, approved);
        }
        ToolPayload action;
        try {
            action = claim(confirmId, speaker, ToolPayload.class);
        } catch (IllegalStateException fault) {
            return storeUnavailable(fault);
        }
        if (action == null) {
            return expired();
        }
        // Stored is not trusted: it must still be a write offered to this user now; the app's API then authorizes it.
        AgentToolCatalog.AgentTool tool = AgentToolCatalog
                .find(AgentToolCatalog.toolsFor(model.get(), speaker.roles()), action.tool())
                .filter(AgentToolCatalog.AgentTool::write).orElse(null);
        List<ExternalAiChatTurn> turns = history.computeIfAbsent(speaker.key(), k -> new ArrayList<>());
        synchronized (turns) {
            Awaiting asked = awaiting.get(speaker.key());
            if (asked == null || !asked.confirmId().equals(confirmId) || !awaiting.remove(speaker.key(), asked)) {
                return confirmOutsideConversation(speaker, tool, action.args(), approved);
            }
            String resultJson;
            if (!approved) {
                resultJson = "{\"status\":0,\"body\":\"The user cancelled this action. Do not retry it unless they ask again.\"}";
            } else if (tool == null) {
                resultJson = "{\"status\":403,\"body\":\"This action is no longer available to this user.\"}";
            } else {
                resultJson = executor.execute(tool, action.args(), credentialsFor(speaker)).toToolResultJson(mapper);
            }
            turns.add(ExternalAiChatTurn.toolResult(action.callId(), action.callName(), resultJson));
            return runLoop(speaker, turns);
        }
    }

    /**
     * The question is no longer in the conversation (restart, reset, or the user went on talking), so there is no
     * tool call a result could answer: do what was confirmed and say how it went.
     */
    private Reply confirmOutsideConversation(Speaker speaker, AgentToolCatalog.AgentTool tool,
            Map<String, Object> args, boolean approved) {
        ChatStrings strings = strings();
        if (!approved) {
            return Reply.text(strings.t("chat.confirm.cancelled", "Cancelled -- nothing was changed."));
        }
        if (tool == null) {
            return expired();
        }
        AgentApiExecutor.Credentials credentials = credentialsFor(speaker);
        AgentApiExecutor.Outcome outcome = executor.execute(tool, args, credentials);
        if (outcome.ok()) {
            return Reply.text(strings.t("chat.confirm.done", "Done."));
        }
        CompiledConcept concept = tool.conceptName() == null ? null
                : model.get().findConcept(tool.conceptName()).orElse(null);
        return Reply.text(strings.t("chat.confirm.failed", "I couldn't do it: {reason}",
                "reason", readable(strings, credentials).refusal(concept, outcome.body())));
    }

    private Reply expired() {
        return Reply.text(strings().t("chat.conversation.expired", "That confirmation has expired. Please ask again."));
    }

    private Reply storeUnavailable(IllegalStateException fault) {
        LOG.warning(fault.getMessage());
        return Reply.text(strings().t("chat.conversation.unavailable", "Sorry, the assistant is unavailable right now."));
    }

    /** The stored action, taken for good; null when there is none this speaker may still answer. */
    private <T> T claim(String confirmId, Speaker speaker, Class<T> type) {
        String payload = pending.claim(confirmId, speaker, Instant.now()).orElse(null);
        if (payload == null) {
            return null;
        }
        try {
            return STORED.readValue(payload, type);
        } catch (JsonProcessingException unreadable) {
            throw new IllegalStateException("a stored chat action could not be read", unreadable);
        }
    }

    private String hold(String idPrefix, Speaker speaker, Object payload) {
        String id = idPrefix + UUID.randomUUID().toString().replace("-", "");
        try {
            pending.put(id, speaker, STORED.writeValueAsString(payload), Instant.now().plus(PENDING_TTL));
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException("a chat action is not valid JSON", impossible);
        }
        return id;
    }

    /** Only what the call would send: a concept write drops every argument the tool does not expose. */
    private static Map<String, Object> storedArguments(AgentToolCatalog.AgentTool tool, Map<String, Object> args) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (args != null) {
            args.forEach((key, value) -> {
                if (tool.kind() != AgentToolCatalog.Kind.CONCEPT || key.equals("id") || tool.exposedFields().contains(key)) {
                    out.put(key, value);
                }
            });
        }
        return out;
    }

    /** P8: the image field's size limit (bytes), so a channel can pick a photo size that fits; null =
     *  no limit declared or photo intake off. */
    public Long photoMaxBytes() {
        return AgentPhotoIntake.target(model.get())
                .flatMap(t -> t.concept().getFields().stream()
                        .filter(f -> f.getName().equalsIgnoreCase(t.intake().getImageField())).findFirst())
                .map(f -> f.getFile() == null ? null : f.getFile().maxSizeBytes())
                .orElse(null);
    }

    /**
     * P8 (G5): a photo sent to the bot. Uploads it into the intake concept's image field, runs the
     * intake procedure over the draft (AI identification), merges caption + defaults, and asks the user
     * to confirm. Nothing is created until Confirm; a cancelled photo's upload is left to the orphan
     * sweeper. Every call goes through the app's REST API as the linked user.
     */
    public Reply handlePhoto(Speaker speaker, byte[] bytes, String contentType, String fileName, String caption) {
        ChatStrings strings = strings();
        AgentPhotoIntake.Target target = AgentPhotoIntake.target(model.get()).orElse(null);
        if (target == null) {
            return Reply.text(strings.t("chat.photo.unsupported",
                    "I can't do anything with photos in this app -- please send text."));
        }
        AgentApiExecutor.Credentials credentials = credentialsFor(speaker);
        ChatReadable readable = readable(strings, credentials);
        AgentApiExecutor.Outcome upload = executor.uploadFile(target.concept().getName(),
                target.intake().getImageField(), bytes, contentType, fileName, credentials);
        Map<String, Object> handle = readMap(upload.body());
        if (!upload.ok() || handle == null) {
            return Reply.text(strings.t("chat.photo.storeFailed", "I couldn't store that photo: {reason}",
                    "reason", readable.refusal(target.concept(), upload.body())));
        }
        Map<String, Object> state = null;
        String procedureNote = "";
        if (target.intake().getProcedure() != null && target.aggregate() != null) {
            AgentApiExecutor.Outcome invoked = executor.postJson(
                    "/api/runtime/aggregate/" + enc(target.aggregate()) + "/invoke/" + enc(target.intake().getProcedure()),
                    AgentPhotoIntake.procedureInput(target, handle, caption), credentials, false);
            state = invoked.ok() ? readMap(invoked.body()) : null;
            if (state == null) {
                LOG.info("photo intake procedure " + target.intake().getProcedure() + " did not answer (HTTP "
                        + invoked.status() + ")");
                procedureNote = "\n" + strings.t("chat.photo.notIdentified", "(I could not read the photo automatically.)");
            }
        }
        Map<String, Object> draft = AgentPhotoIntake.draft(target, speaker.username(), handle, caption, state);
        String label = readable.conceptLabel(target.concept());
        List<String> missing = AgentPhotoIntake.missingRequired(target, draft);
        if (!missing.isEmpty()) {
            String captionField = target.intake().getCaptionField();
            String hint = captionField != null && missing.contains(captionField)
                    ? " " + strings.t("chat.photo.captionHint", "Send the photo again with a caption -- it becomes the {field}.",
                            "field", readable.fieldLabel(target.concept(), captionField)) : "";
            String fields = String.join(", ", missing.stream()
                    .map(name -> readable.fieldLabel(target.concept(), name)).toList());
            return Reply.text(strings.t("chat.photo.missing", "I can't make a {what} from that photo yet: missing {fields}.",
                    "what", label, "fields", fields) + hint + procedureNote);
        }
        String id = hold(PHOTO_PREFIX, speaker, new PhotoPayload(target.concept().getName(), draft));
        String text = strings.t("chat.photo.new", "New {what} from your photo:", "what", label)
                + readable.draftLines(target.concept(), draft, target.intake().getImageField());
        return new Reply(text + "\n" + strings.t("chat.photo.save", "Save it?") + procedureNote, id);
    }

    private Reply confirmPhoto(Speaker speaker, String confirmId, boolean approved) {
        ChatStrings strings = strings();
        PhotoPayload photo;
        try {
            photo = claim(confirmId, speaker, PhotoPayload.class);
        } catch (IllegalStateException fault) {
            return storeUnavailable(fault);
        }
        // The route comes from the model as it is now; a photo for another concept than intake's is refused.
        AgentPhotoIntake.Target target = photo == null ? null : AgentPhotoIntake.target(model.get())
                .filter(t -> t.concept().getName().equals(photo.concept())).orElse(null);
        if (target == null) {
            return Reply.text(strings.t("chat.photo.expired", "That photo has expired. Please send it again."));
        }
        if (!approved) {
            return Reply.text(strings.t("chat.photo.discarded", "Discarded."));
        }
        AgentApiExecutor.Credentials credentials = credentialsFor(speaker);
        AgentApiExecutor.Outcome created = executor.postJson(
                "/api/concepts/" + enc(target.route()), photo.draft(), credentials, true);
        ChatReadable readable = readable(strings, credentials);
        String label = readable.conceptLabel(target.concept());
        if (!created.ok()) {
            return Reply.text(created.status() == 403
                    ? strings.t("chat.photo.notAllowed", "You are not allowed to add a {what}.", "what", label)
                    : strings.t("chat.photo.saveFailed", "I couldn't save it: {reason}",
                            "reason", readable.refusal(target.concept(), created.body())));
        }
        return Reply.text(strings.t("chat.photo.saved", "Saved -- the {what} is in the app.", "what", label));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(String body) {
        try {
            Object parsed = mapper.readValue(body == null ? "" : body, Object.class);
            return parsed instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
        } catch (Exception notJson) {
            return null;
        }
    }

    private static String enc(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
    }

    private Reply runLoop(Speaker speaker, List<ExternalAiChatTurn> turns) {
        List<AgentToolCatalog.AgentTool> tools = AgentToolCatalog.toolsFor(model.get(), speaker.roles());
        List<ExternalAiToolSpec> specs = tools.stream()
                .map(t -> new ExternalAiToolSpec(t.name(), t.description(), t.inputSchema())).toList();
        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            ExternalAiToolChatResult result;
            try {
                result = ai.chatWithTools(new ExternalAiToolChatRequest(
                        vendorId, modelId, systemPrompt(speaker), specs, List.copyOf(turns), effort));
            } catch (RuntimeException failed) {
                LOG.warning("the assistant call failed: " + failed.getClass().getSimpleName());
                return Reply.text(strings().t("chat.conversation.unavailable",
                        "Sorry, the assistant is unavailable right now."));
            }
            turns.add(result.assistantTurn());
            trim(turns);
            if (!result.wantsTools()) {
                String text = result.assistantTurn().text();
                return Reply.text(text == null || text.isBlank()
                        ? strings().t("chat.conversation.noAnswer", "(no answer)") : text);
            }
            List<ExternalAiToolCall> calls = result.assistantTurn().toolCalls();
            for (int c = 0; c < calls.size(); c++) {
                ExternalAiToolCall call = calls.get(c);
                AgentToolCatalog.AgentTool tool = AgentToolCatalog.find(tools, call.name()).orElse(null);
                if (tool == null) {
                    turns.add(ExternalAiChatTurn.toolResult(call.id(), call.name(),
                            "{\"status\":404,\"body\":\"No such tool for this user.\"}"));
                    continue;
                }
                if (tool.write() && tool.confirmWrites()) {
                    // Stop here and ask the human. EVERY other call of this assistant turn must still
                    // get a result, or OpenAI/Anthropic reject the next request ("tool_call without
                    // response"). The pending call's own result is added by handleConfirmation; the
                    // adapter merges consecutive tool turns into one vendor message (A2.3).
                    for (int rest = c + 1; rest < calls.size(); rest++) {
                        turns.add(ExternalAiChatTurn.toolResult(calls.get(rest).id(), calls.get(rest).name(),
                                "{\"status\":0,\"body\":\"Not run: waiting for the user to confirm an earlier action. "
                                        + "Issue it again afterwards if still needed.\"}"));
                    }
                    String id = hold("p-", speaker, new ToolPayload(tool.name(),
                            storedArguments(tool, call.arguments()), call.id(), call.name()));
                    awaiting.put(speaker.key(), new Awaiting(id, call));
                    return new Reply(readable(strings(), credentialsFor(speaker)).confirmation(tool, call.arguments()), id);
                }
                String resultJson = executor.execute(tool, call.arguments(), credentialsFor(speaker)).toToolResultJson(mapper);
                turns.add(ExternalAiChatTurn.toolResult(call.id(), call.name(), resultJson));
            }
        }
        return Reply.text(strings().t("chat.conversation.tooManySteps",
                "I could not finish that in a few steps. Could you say it more simply?"));
    }

    private AgentApiExecutor.Credentials credentialsFor(Speaker speaker) {
        String token = links.mintShortLivedToken(speaker.tenantId(), speaker.username()).orElse(null);
        if (token == null) {
            // No signing key configured -- the loopback call will 401, which the LLM then explains
            // to the user via the normal tool-error path. Never silently send unauthenticated.
            return new AgentApiExecutor.Credentials(null, null, speaker.channel());
        }
        return new AgentApiExecutor.Credentials("Authorization", "Bearer " + token, speaker.channel());
    }

    private String systemPrompt(Speaker speaker) {
        var access = model.get().getAgentAccess();
        String assistantName = access != null && access.getAssistant() != null && access.getAssistant().getName() != null
                ? access.getAssistant().getName() : model.get().getNamespace() + " assistant";
        String instructions = access != null && access.getAssistant() != null && access.getAssistant().getInstructions() != null
                ? access.getAssistant().getInstructions() : "";
        return """
                You are %s, the assistant of the business application "%s".
                You are talking to the user "%s" (roles: %s) through %s.
                Rules you must always follow:
                - Only state facts you got from a tool result in this conversation. Never invent records, ids, prices or stock.
                - To find a record's id, list or search first; never guess an id.
                - If a tool returns status 403, tell the user they are not allowed to do that. Do not retry.
                - If a tool returns an error, explain it in plain words and suggest what to change.
                - Keep answers short; this is a chat app.
                - Write your answers in %s unless the user writes in another language.
                - Never show the user record ids (UUIDs), internal field names or raw JSON; use names and labels.
                - When the user shares a location, use its coordinates for latitude/longitude fields; if nothing needs a
                  location, say you received it and that there is nowhere to save it.
                %s
                """.formatted(assistantName, model.get().getNamespace(), speaker.username(), speaker.roles(),
                speaker.channel(), "pt".equals(strings().language()) ? "Brazilian Portuguese" : "English", instructions);
    }

    private void resetIfIdle(Speaker speaker) {
        Instant now = Instant.now();
        Instant last = lastSeen.put(speaker.key(), now);
        if (last != null && last.plus(IDLE_RESET).isBefore(now)) {
            history.remove(speaker.key());
            awaiting.remove(speaker.key());
        }
    }

    /** Keep the newest turns, but never cut between an assistant tool call and its tool result. */
    private static void trim(List<ExternalAiChatTurn> turns) {
        while (turns.size() > MAX_TURNS_KEPT) {
            turns.remove(0);
            while (!turns.isEmpty() && !"user".equals(turns.get(0).role())) {
                turns.remove(0);
            }
        }
    }
}
