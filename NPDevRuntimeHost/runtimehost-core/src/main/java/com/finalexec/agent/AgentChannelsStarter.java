package com.finalexec.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.ModelHolder;
import com.finalexec.oauth.PublicBaseUrl;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessAssistant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ports.ExternalAiCapabilityContract;
import com.npdev.kernel.ports.ExternalAiVendorSummary;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * AGENT-1 (A7.3): starts/stops the agent chat channels. Telegram starts iff the model enables
 * {@code agentAccess.channels.telegram} AND {@code NPDEV_TELEGRAM_BOT_TOKEN} is set -- otherwise
 * logs exactly which of the two is missing, once, rather than failing boot (a model shipped with
 * the channel enabled but no token configured yet is a normal, mid-setup state, not an error).
 * WhatsApp (A10) follows the same rule with its four {@code NPDEV_WHATSAPP_*} secrets; it has no
 * thread of its own -- {@code AgentWhatsAppWebhookController} hands it each delivery.
 */
@Component
public final class AgentChannelsStarter {

    private static final Logger LOG = Logger.getLogger(AgentChannelsStarter.class.getName());

    private final ModelHolder modelHolder;
    private final ObjectMapper mapper;
    private final AgentLinkService links;
    private final AgentApiExecutor executor;
    private final ObjectProvider<ExternalAiCapabilityContract> aiProvider;
    private final ObjectProvider<DataSource> dataSourceProvider;
    private final String telegramBotToken;
    private final String telegramApiBase;
    private final String publicBaseUrl;
    private final String agentVendor;
    private final String agentModel;
    private final String whatsappPhoneNumberId;
    private final String whatsappAccessToken;
    private final String whatsappAppSecret;
    private final String whatsappVerifyToken;
    private final String whatsappApiBase;

    private volatile TelegramChannel telegramChannel;
    private volatile WhatsAppChannel whatsappChannel;
    private AgentConversationService conversations;

    public AgentChannelsStarter(
            ModelHolder modelHolder,
            ObjectMapper mapper,
            AgentLinkService links,
            AgentApiExecutor executor,
            ObjectProvider<ExternalAiCapabilityContract> aiProvider,
            ObjectProvider<DataSource> dataSourceProvider,
            @Value("${NPDEV_TELEGRAM_BOT_TOKEN:}") String telegramBotToken,
            // P8: a self-hosted Bot API server (telegram-bot-api, no 20 MB download cap) or a test fake;
            // blank = api.telegram.org. Shape: "<base>/bot" -- files are then served from "<base>/file/bot".
            @Value("${NPDEV_TELEGRAM_API_BASE:}") String telegramApiBase,
            PublicBaseUrl publicAddress,
            @Value("${NPDEV_AGENT_VENDOR:}") String agentVendor,
            @Value("${NPDEV_AGENT_MODEL:}") String agentModel,
            @Value("${NPDEV_WHATSAPP_PHONE_NUMBER_ID:}") String whatsappPhoneNumberId,
            @Value("${NPDEV_WHATSAPP_ACCESS_TOKEN:}") String whatsappAccessToken,
            @Value("${NPDEV_WHATSAPP_APP_SECRET:}") String whatsappAppSecret,
            @Value("${NPDEV_WHATSAPP_VERIFY_TOKEN:}") String whatsappVerifyToken,
            // P8: a Graph API stand-in (a test fake, or a proxy); blank = graph.facebook.com/v21.0.
            @Value("${NPDEV_WHATSAPP_API_BASE:}") String whatsappApiBase
    ) {
        this.modelHolder = modelHolder;
        this.mapper = mapper;
        this.links = links;
        this.executor = executor;
        this.aiProvider = aiProvider;
        this.dataSourceProvider = dataSourceProvider;
        this.telegramBotToken = telegramBotToken;
        this.telegramApiBase = telegramApiBase;
        // B38: configured or the hosting provider's address; no request is involved, so nothing else can be trusted.
        this.publicBaseUrl = publicAddress.fixed().orElse("");
        this.agentVendor = agentVendor == null || agentVendor.isBlank() ? null : agentVendor;
        this.agentModel = agentModel == null || agentModel.isBlank() ? null : agentModel;
        this.whatsappPhoneNumberId = whatsappPhoneNumberId;
        this.whatsappAccessToken = whatsappAccessToken;
        this.whatsappAppSecret = whatsappAppSecret;
        this.whatsappVerifyToken = whatsappVerifyToken;
        this.whatsappApiBase = whatsappApiBase;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        var access = modelHolder.get().getAgentAccess();
        boolean telegramWanted = access != null && access.getChannels() != null
                && access.getChannels().getTelegram().isEnabled();
        boolean whatsappWanted = access != null && access.getChannels() != null
                && access.getChannels().getWhatsapp().isEnabled();
        boolean tokenPresent = present(telegramBotToken);

        if (telegramWanted && tokenPresent) {
            TelegramChannel channel = new TelegramChannel(telegramBotToken, mapper, links, conversations(), publicBaseUrl,
                    telegramApiBase).strings(this::chatStrings);
            this.telegramChannel = channel;
            channel.start();
        } else if (telegramWanted) {
            LOG.info("agentAccess.channels.telegram is enabled but NPDEV_TELEGRAM_BOT_TOKEN is not set -- "
                    + "Telegram channel not started.");
        }

        if (whatsappWanted) {
            List<String> missing = new ArrayList<>();
            String[][] secrets = {
                    {"NPDEV_WHATSAPP_PHONE_NUMBER_ID", whatsappPhoneNumberId},
                    {"NPDEV_WHATSAPP_ACCESS_TOKEN", whatsappAccessToken},
                    {"NPDEV_WHATSAPP_APP_SECRET", whatsappAppSecret},
                    {"NPDEV_WHATSAPP_VERIFY_TOKEN", whatsappVerifyToken},
            };
            for (String[] secret : secrets) {
                if (!present(secret[1])) {
                    missing.add(secret[0]);
                }
            }
            if (missing.isEmpty()) {
                this.whatsappChannel = new WhatsAppChannel(whatsappPhoneNumberId, whatsappAccessToken,
                        whatsappAppSecret, whatsappVerifyToken, mapper, links, conversations(), publicBaseUrl,
                        whatsappApiBase).strings(this::chatStrings);
                LOG.info("WhatsApp channel ready: Meta must deliver to <public https address>/api/hooks/agent/whatsapp.");
            } else {
                LOG.info("agentAccess.channels.whatsapp is enabled but " + String.join(", ", missing)
                        + " not set -- WhatsApp channel not started.");
            }
        }

        logAiKeyWarningIfNeeded();
    }

    private ChatStrings chatStrings() {
        return ChatStrings.forModel(modelHolder.get());
    }

    /** One conversation service for every chat channel -- {@code Speaker.key()} already carries the
     *  channel, so Telegram and WhatsApp histories never mix. */
    private AgentConversationService conversations() {
        if (conversations == null) {
            ExternalAiCapabilityContract ai = aiProvider.getIfAvailable();
            if (ai == null) {
                LOG.warning("A chat channel is enabled but no external-AI provider is wired "
                        + "(set NPDEV_EXTERNALAI_PROVIDER=http); the channel will start but every "
                        + "chat answer will fail.");
            }
            CompiledModel model = modelHolder.get();
            AssistantChoice choice = chooseAssistant(agentVendor, agentModel,
                    model.getAgentAccess() == null ? null : model.getAgentAccess().getAssistant(),
                    model.getExternalAi() == null ? List.of() : model.getExternalAi().getVendors());
            conversations = new AgentConversationService(
                    modelHolder::get, ai == null ? new DenyingAi() : ai, executor, links, mapper,
                    choice.vendor(), choice.model(), choice.effort(),
                    new PendingActionStore(dataSourceProvider::getIfAvailable));
        }
        return conversations;
    }

    /**
     * AIP-3 (3.5): with no NPDEV_AGENT_VENDOR the assistant uses the first vendor the model opted into
     * ({@code externalAi.vendors}); a model that lists none keeps the old {@code gemini}. The model then
     * defaults to that vendor's catalogue model unless NPDEV_AGENT_MODEL names one.
     */
    /** The vendor, model (null = the vendor's catalogue default) and effort the assistant chats with. */
    record AssistantChoice(String vendor, String model, String effort) {
    }

    /**
     * AIP-3 (3.4a): NPDEV_AGENT_VENDOR / NPDEV_AGENT_MODEL (an operator's override on the running app) win; then
     * the model's {@code agentAccess.assistant.profile}, already resolved by the compiler; then the first
     * {@code externalAi.vendors} entry (3.5). The profile's model is used only with the profile's vendor. The
     * effort is the assistant's own or its profile's, whichever vendor ends up chosen; a vendor without an
     * effort setting drops it.
     */
    static AssistantChoice chooseAssistant(String envVendor, String envModel, CompiledAgentAccessAssistant assistant,
                                           List<String> modelVendors) {
        String profileVendor = assistant == null ? null : assistant.getVendor();
        String effort = assistant == null ? null : assistant.getEffort();
        if (envVendor != null) {
            return new AssistantChoice(envVendor, envModel, effort);
        }
        if (present(profileVendor)) {
            return new AssistantChoice(profileVendor, envModel != null ? envModel : assistant.getModel(), effort);
        }
        return new AssistantChoice(defaultVendor(modelVendors), envModel, effort);
    }

    static String defaultVendor(List<String> modelVendors) {
        return modelVendors.stream().filter(AgentChannelsStarter::present).map(String::trim).findFirst()
                .orElse("gemini");
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private void logAiKeyWarningIfNeeded() {
        var access = modelHolder.get().getAgentAccess();
        if (access == null) {
            return;
        }
        ExternalAiCapabilityContract ai = aiProvider.getIfAvailable();
        boolean anyKeyPresent = ai != null && ai.configuredVendors().stream().anyMatch(ExternalAiVendorSummary::keyPresent);
        if (!anyKeyPresent) {
            LOG.warning("This app declares agentAccess but no external-AI vendor has a configured API key "
                    + "(secrets/agent-proxy.env) -- the MCP endpoint still works (the calling agent brings "
                    + "its own model), but every Telegram/WhatsApp chat answer will be an error.");
        }
    }

    public TelegramChannel telegramChannel() {
        return telegramChannel;
    }

    /** Null unless the model enables WhatsApp and all four secrets are set. */
    public WhatsAppChannel whatsappChannel() {
        return whatsappChannel;
    }

    @PreDestroy
    public void stop() {
        TelegramChannel channel = telegramChannel;
        if (channel != null) {
            channel.stop();
        }
        WhatsAppChannel whatsapp = whatsappChannel;
        if (whatsapp != null) {
            whatsapp.stop();
        }
    }

    /** Fail-closed fallback when no ExternalAiCapabilityContract bean exists at all, so
     *  AgentConversationService.ai never needs a null check. */
    private static final class DenyingAi implements ExternalAiCapabilityContract {
        @Override
        public com.npdev.kernel.ports.ExternalAiVerdictRecord ingestVerdict(
                String missionId, String vendorId, String verdictJson) {
            throw new com.npdev.kernel.ports.ExternalAiEgressDeniedException(
                    "EGRESS_DENIED_NOT_CONFIGURED", "This app has no external-AI provider wired.");
        }
    }
}
