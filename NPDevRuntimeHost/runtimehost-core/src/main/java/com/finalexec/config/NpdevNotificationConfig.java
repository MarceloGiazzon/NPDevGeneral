package com.finalexec.config;

import com.finalexec.collab.RecordCommentService;
import com.finalexec.notify.InMemoryNotificationStore;
import com.finalexec.notify.MentionNotificationNotifier;
import com.finalexec.notify.JdbcNotificationStore;
import com.finalexec.notify.NotificationStore;
import com.finalexec.notify.NotifyCapabilityHandler;
import com.finalexec.notify.PushGateway;
import com.finalexec.notify.webpush.WebPushService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.finalexec.db.SideChannelPool;
import javax.sql.DataSource;
import java.util.logging.Logger;

/**
 * PROC-4: in-app notifications. Persistent (npdev_notification) when {@code npdev.storage.mode=jdbc},
 * in-memory otherwise -- the same property pair {@code NpdevRuntimeModeConfig} uses for its stores.
 */
@Configuration
public class NpdevNotificationConfig {

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public NotificationStore inMemoryNotificationStore(WebPushService webPush) {
        return webPush.wrap(new InMemoryNotificationStore());
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public NotificationStore jdbcNotificationStore(SideChannelPool sideChannel, WebPushService webPush) {
        return webPush.wrap(new JdbcNotificationStore(sideChannel.dataSource()));
    }

    /**
     * Web push: the same notices also reach the recipient's devices. Off unless {@code notify.webPush.enabled} is set
     * in the app's config.json (or {@code NPDEV_NOTIFY_WEBPUSH_ENABLED}), and always off in an app without logins --
     * a subscription has to belong to a signed-in person.
     */
    @Bean
    public WebPushService webPushService(
            @Value("${npdev.notify.web-push.enabled:false}") boolean enabled,
            @Value("${npdev.notify.web-push.contact:}") String contact,
            @Value("${npdev.notify.web-push.vapid-public-key:}") String vapidPublicKey,
            @Value("${npdev.notify.web-push.vapid-private-key:}") String vapidPrivateKey,
            @Value("${npdev.notify.web-push.key-file:secrets/web-push-vapid.properties}") String keyFile,
            @Value("${npdev.notify.web-push.allowed-hosts:}") String allowedHosts,
            @Value("${npdev.auth.enabled:true}") boolean authEnabled,
            @Value("${npdev.auth.mode:apikey}") String authMode,
            @Value("${npdev.storage.mode:in-memory}") String storageMode,
            ObjectProvider<SideChannelPool> sideChannel,
            ObjectProvider<ModelHolder> modelHolder) {
        if (!enabled) {
            return WebPushService.off();
        }
        if (!authEnabled || "none".equalsIgnoreCase(authMode.trim())) {
            Logger.getLogger(NpdevNotificationConfig.class.getName())
                    .warning("web push is OFF: this app has no logins, so a device would belong to nobody");
            return WebPushService.off();
        }
        DataSource dataSource = "jdbc".equalsIgnoreCase(storageMode) ? sideChannel.getObject().dataSource() : null;
        ModelHolder holder = modelHolder.getIfAvailable();
        return WebPushService.start(
                new WebPushService.Settings(vapidPublicKey, vapidPrivateKey, keyFile, contact, allowedHosts),
                dataSource, holder == null ? null : holder::get);
    }

    /** PROC-5 mentions land in the bell; NpdevCollaborationConfig picks this bean up by type. */
    @Bean
    public RecordCommentService.MentionNotifier mentionNotificationNotifier(NotificationStore store) {
        return new MentionNotificationNotifier(store, System::currentTimeMillis);
    }

    /** N1: off unless {@code npdev.notify.push.url} is set. The key is read from the env var NAMED by key-env. */
    @Bean
    public PushGateway pushGateway(
            @Value("${npdev.notify.push.url:}") String url,
            @Value("${npdev.notify.push.key-env:}") String keyEnv,
            @Value("${npdev.notify.push.format:generic}") String format,
            @Value("${npdev.notify.push.ntfy-topic-prefix:}") String topicPrefix) {
        return new PushGateway(url, keyEnv, format, topicPrefix, 1000L, null);
    }

    @Bean
    public NotifyCapabilityHandler notifyCapabilityHandler(NotificationStore store, PushGateway pushGateway) {
        return new NotifyCapabilityHandler(store, System::currentTimeMillis, pushGateway);
    }
}
