package com.finalexec.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.agent.AgentChannelsStarter;
import com.finalexec.agent.AgentLinkService;
import com.finalexec.agent.TelegramChannel;
import com.finalexec.agent.WhatsAppChannel;
import com.finalexec.config.ModelHolder;
import com.finalexec.oauth.PublicBaseUrl;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.ExternalAiCapabilityContract;
import com.npdev.kernel.ports.ExternalAiVendorSummary;
import com.npdev.runtime.support.IdentityRoleLookup;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.security.PrivateKey;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AGENT-1 (A5.2, A6.3): endpoints an authenticated app user calls to manage their own agent
 * access -- minting an MCP token, and linking/unlinking Telegram/WhatsApp. The status probe lands
 * here too in A9.
 *
 * <p>jwt-mode only: an MCP token is itself a JWT, so this endpoint needs the same signing key
 * {@code OAuthGoogleController}/{@code LoginController} use for session tokens. apiKey/none apps
 * get no route here (the class never registers), matching {@code OAuthGoogleController}'s own
 * {@code @ConditionalOnProperty} gate -- and, like every other jwt-only controller, it lives in
 * {@code com.finalexec.auth}, not {@code com.finalexec.api}: the runtime-surface manifest
 * classifies {@code com.finalexec.api} controllers, which must exist in EVERY auth mode, so a
 * conditional one there reads as a phantom entry ({@code SupportedCoreControllerBlackBoxIntegrationTest}).
 */
@RestController
@ConditionalOnProperty(name = "npdev.auth.mode", havingValue = "jwt")
public class AgentLinkController {

    private static final long DEFAULT_MCP_TOKEN_DAYS = 30;
    /** Stands for the app's address in the ready-made commands when the app has none to publish (B38). */
    private static final String ADDRESS_PLACEHOLDER = "https://YOUR-APP-ADDRESS";

    private final RuntimeContextService runtimeContextService;
    private final ModelHolder modelHolder;
    private final DataSource dataSource;
    private final AgentLinkService linkService;
    private final AgentChannelsStarter channelsStarter;
    private final ObjectProvider<ExternalAiCapabilityContract> aiProvider;
    private final JwtSigner mcpTokenSigner;
    private final long mcpTokenExpirySeconds;
    private final String telegramBotUsername;
    private final String whatsappPhoneDisplay;
    private final PublicBaseUrl publicBaseUrl;

    public AgentLinkController(
            RuntimeContextService runtimeContextService,
            ModelHolder modelHolder,
            DataSource dataSource,
            AgentLinkService linkService,
            AgentChannelsStarter channelsStarter,
            ObjectProvider<ExternalAiCapabilityContract> aiProvider,
            ObjectMapper objectMapper,
            PublicBaseUrl publicBaseUrl,
            @Value("${npdev.auth.jwt.private-key-path:}") String privateKeyPath,
            @Value("${npdev.auth.jwt.issuer:}") String issuer,
            @Value("${npdev.auth.jwt.audience:}") String audience,
            @Value("${NPDEV_AGENT_MCP_TOKEN_DAYS:30}") long mcpTokenDays,
            @Value("${NPDEV_TELEGRAM_BOT_USERNAME:}") String telegramBotUsername,
            @Value("${NPDEV_WHATSAPP_PHONE_DISPLAY:}") String whatsappPhoneDisplay
    ) throws Exception {
        this.publicBaseUrl = publicBaseUrl;
        this.runtimeContextService = runtimeContextService;
        this.modelHolder = modelHolder;
        this.dataSource = dataSource;
        this.linkService = linkService;
        this.channelsStarter = channelsStarter;
        this.aiProvider = aiProvider;
        this.telegramBotUsername = telegramBotUsername;
        this.whatsappPhoneDisplay = whatsappPhoneDisplay;
        long days = mcpTokenDays > 0 ? mcpTokenDays : DEFAULT_MCP_TOKEN_DAYS;
        this.mcpTokenExpirySeconds = days * 24 * 60 * 60;
        PrivateKey privateKey = (privateKeyPath == null || privateKeyPath.isBlank())
                ? null
                : JwtSigner.loadPrivateKey(LoginController.readKeyFile(
                        new DefaultResourceLoader(), privateKeyPath));
        this.mcpTokenSigner = privateKey == null
                ? null
                : new JwtSigner(objectMapper, privateKey, issuer, audience, mcpTokenExpirySeconds);
    }

    /**
     * Creates a 10-minute link code for the calling user and returns the deep links a Telegram/
     * WhatsApp channel's connect button can offer -- {@code null} for a channel the model does not
     * enable (A1.11 already guarantees telegram/whatsapp enabled implies jwt mode + identity pack,
     * so this endpoint existing at all means those prerequisites hold).
     */
    @PostMapping("/api/agent/link-code")
    public ResponseEntity<Map<String, Object>> createLinkCode(HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        AgentLinkService.CreatedCode created = linkService.createCode(context.tenantId(), context.actorId());

        var access = modelHolder.get().getAgentAccess();
        boolean telegramEnabled = access != null && access.getChannels() != null
                && access.getChannels().getTelegram().isEnabled();
        boolean whatsappEnabled = access != null && access.getChannels() != null
                && access.getChannels().getWhatsapp().isEnabled();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", created.code());
        body.put("expiresAt", DateTimeFormatter.ISO_INSTANT.format(created.expiresAt()));
        if (telegramEnabled && telegramBotUsername != null && !telegramBotUsername.isBlank()) {
            Map<String, Object> telegram = new LinkedHashMap<>();
            telegram.put("botUsername", telegramBotUsername);
            telegram.put("deepLink", "https://t.me/" + telegramBotUsername + "?start=" + created.code());
            body.put("telegram", telegram);
        } else {
            body.put("telegram", null);
        }
        if (whatsappEnabled && whatsappPhoneDisplay != null && !whatsappPhoneDisplay.isBlank()) {
            Map<String, Object> whatsapp = new LinkedHashMap<>();
            whatsapp.put("phoneDisplay", whatsappPhoneDisplay);
            whatsapp.put("linkCommand", "link " + created.code());
            body.put("whatsapp", whatsapp);
        } else {
            body.put("whatsapp", null);
        }
        return ResponseEntity.ok(body);
    }

    /** The current user's own linked channels. */
    @GetMapping("/api/agent/links")
    public ResponseEntity<Map<String, Object>> links(HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        List<String> providers = linkService.linkedProviders(context.tenantId(), context.actorId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("linked", new ArrayList<>(providers));
        return ResponseEntity.ok(body);
    }

    /**
     * Unlinks the given channel from the account linked to it, scoped to the CALLING user: the
     * provider/subject pair deleted must already resolve back to this user, so one user can never
     * unlink another's channel by guessing a provider name.
     */
    @DeleteMapping("/api/agent/links/{provider}")
    public ResponseEntity<Map<String, Object>> unlink(@PathVariable String provider, HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        boolean removed = linkService.unlinkForUser(provider, context.tenantId(), context.actorId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", removed);
        return ResponseEntity.ok(body);
    }

    /**
     * Mints an MCP bearer token for the CALLING user, with their CURRENT roles and token version
     * (re-resolved from the identity pack, not copied from the inbound token's own claims -- "current"
     * is the point: a role granted after the caller's own session JWT was minted is reflected here).
     * Changing the user's password bumps {@code token_version}, which revokes every MCP token the same
     * way it revokes every session (existing behavior, reused -- not new). The token is an AI assistant's
     * ({@link JwtSigner#signMcp}): it opens the MCP endpoint and nothing else.
     */
    @PostMapping("/api/agent/mcp-token")
    public ResponseEntity<Map<String, Object>> mintMcpToken(HttpServletRequest request) {
        if (mcpTokenSigner == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "no JWT signing key configured (npdev.auth.jwt.private-key-path)");
        }
        ExecutionContext context = runtimeContextService.currentContext(request);

        Set<String> roles = IdentityPackTableNames.tryResolve(modelHolder.get())
                .map(tables -> IdentityRoleLookup.rolesFor(dataSource, tables, context.tenantId(), context.actorId()))
                .orElseGet(() -> context.roles());
        int tokenVersion = IdentityPackTableNames.tryResolve(modelHolder.get())
                .map(tables -> IdentityRoleLookup.tokenVersion(dataSource, tables, context.tenantId(), context.actorId()))
                .orElse(0);

        String token = mcpTokenSigner.signMcp(context.tenantId(), context.actorId(), roles, tokenVersion, null, null);
        String base = publicBaseUrl.of(request);
        String mcpUrl = (base == null ? ADDRESS_PLACEHOLDER : base) + "/api/mcp";

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("expiresAt", DateTimeFormatter.ISO_INSTANT.format(Instant.now().plusSeconds(mcpTokenExpirySeconds)));
        // B38: the token works either way; only the address is unknown, and the commands then carry a
        // placeholder the page fills with the address the person's own browser is on.
        body.put("mcpUrl", base == null ? null : mcpUrl);
        if (base == null) {
            body.put("mcpUrlProblem", PublicBaseUrl.UNKNOWN_MESSAGE);
            body.put("addressPlaceholder", ADDRESS_PLACEHOLDER);
        }
        body.put("claudeCodeCommand", "claude mcp add --transport http " + namespaceSlug()
                + " " + mcpUrl + " --header \"Authorization: Bearer " + token + "\"");
        body.put("claudeDesktopConfig", claudeDesktopConfig(mcpUrl, token));
        return ResponseEntity.ok(body);
    }

    /** P8: Claude Desktop's {@code claude_desktop_config.json} only launches local (stdio) servers, so
     *  the HTTP endpoint is bridged by {@code mcp-remote}. The header travels through an env var because
     *  a space inside an {@code args} entry is mangled on Windows. */
    String claudeDesktopConfig(String mcpUrl, String token) {
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("command", "npx");
        server.put("args", List.of("-y", "mcp-remote", mcpUrl, "--header", "Authorization:${NPDEV_MCP_AUTH}"));
        server.put("env", Map.of("NPDEV_MCP_AUTH", "Bearer " + token));
        try {
            return new ObjectMapper().writerWithDefaultPrettyPrinter()
                    .writeValueAsString(Map.of("mcpServers", Map.of(namespaceSlug(), server)));
        } catch (Exception impossible) {
            return "";
        }
    }

    /**
     * AGENT-1 (A9.2): operator-facing status probe. SUPERUSER-only, same idiom
     * {@code AgentProxyController.requireSuperUser} uses. No secrets, no field whose name matches
     * the platform's redaction pattern (token|secret|apikey|...) -- {@code keyPresent} and
     * {@code botUsername} are the non-sensitive shapes those values take.
     */
    @GetMapping("/api/agent/status")
    public ResponseEntity<Map<String, Object>> status(HttpServletRequest request) {
        requireSuperUser(request);
        var access = modelHolder.get().getAgentAccess();

        Map<String, Object> channels = new LinkedHashMap<>();
        boolean mcpEnabled = access != null && access.getChannels() != null && access.getChannels().getMcp().isEnabled();
        boolean telegramEnabled = access != null && access.getChannels() != null
                && access.getChannels().getTelegram().isEnabled();
        boolean whatsappEnabled = access != null && access.getChannels() != null
                && access.getChannels().getWhatsapp().isEnabled();
        channels.put("mcp", mcpEnabled);
        channels.put("telegram", telegramEnabled);
        channels.put("whatsapp", whatsappEnabled);

        TelegramChannel telegramChannel = channelsStarter == null ? null : channelsStarter.telegramChannel();
        Map<String, Object> telegram = new LinkedHashMap<>();
        telegram.put("running", telegramChannel != null && telegramChannel.isRunning());
        telegram.put("botUsername", telegramChannel == null ? "" : telegramChannel.botUsername());
        telegram.put("lastPollOk", telegramChannel == null || telegramChannel.lastPollOk() == null
                ? null : DateTimeFormatter.ISO_INSTANT.format(telegramChannel.lastPollOk()));

        // WhatsApp has no poll loop: "running" means configured and accepting deliveries; whether
        // Meta can actually reach the webhook shows up as lastInboundAt.
        WhatsAppChannel whatsappChannel = channelsStarter == null ? null : channelsStarter.whatsappChannel();
        Map<String, Object> whatsapp = new LinkedHashMap<>();
        whatsapp.put("running", whatsappChannel != null);
        whatsapp.put("webhookPath", "/api/hooks/agent/whatsapp");
        whatsapp.put("lastInboundAt", whatsappChannel == null || whatsappChannel.lastInboundAt() == null
                ? null : DateTimeFormatter.ISO_INSTANT.format(whatsappChannel.lastInboundAt()));
        whatsapp.put("lastSendOk", whatsappChannel == null ? null : whatsappChannel.lastSendOk());

        ExternalAiCapabilityContract ai = aiProvider.getIfAvailable();
        List<ExternalAiVendorSummary> vendors = ai == null ? List.of() : ai.configuredVendors();
        Map<String, Object> aiStatus = new LinkedHashMap<>();
        aiStatus.put("vendor", vendors.stream().map(ExternalAiVendorSummary::vendorId).findFirst().orElse(""));
        aiStatus.put("keyPresent", vendors.stream().anyMatch(ExternalAiVendorSummary::keyPresent));

        Map<String, Object> linkedAccounts = new LinkedHashMap<>();
        linkedAccounts.put("telegram", linkService.linkedCount("telegram"));
        linkedAccounts.put("whatsapp", linkService.linkedCount("whatsapp"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("channels", channels);
        body.put("telegram", telegram);
        body.put("whatsapp", whatsapp);
        body.put("ai", aiStatus);
        body.put("linkedAccounts", linkedAccounts);
        String base = publicBaseUrl.of(request);
        body.put("mcpUrl", base == null ? null : base + "/api/mcp");
        if (base == null) {
            body.put("mcpUrlProblem", PublicBaseUrl.UNKNOWN_MESSAGE);
        }
        return ResponseEntity.ok(body);
    }

    private void requireSuperUser(HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (!context.hasRole("SUPERUSER")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
    }

    private String namespaceSlug() {
        String namespace = modelHolder.get().getNamespace();
        if (namespace == null || namespace.isBlank()) {
            return "npdev-app";
        }
        return namespace.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_-]", "-");
    }
}
