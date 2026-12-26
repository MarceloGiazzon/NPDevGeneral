package com.finalexec.notify.webpush;

import com.finalexec.notify.NotificationStore;

import java.util.List;
import java.util.logging.Logger;

/**
 * Whatever lands in the bell ({@code notify.send}, an @mention) also goes to the recipient's devices. The push is
 * started after the row is stored and can never fail the insert.
 */
final class PushingNotificationStore implements NotificationStore {

    private static final Logger LOG = Logger.getLogger(PushingNotificationStore.class.getName());

    private final NotificationStore delegate;
    private final WebPushService push;

    PushingNotificationStore(NotificationStore delegate, WebPushService push) {
        this.delegate = delegate;
        this.push = push;
    }

    @Override
    public void insert(Notification notification) {
        delegate.insert(notification);
        try {
            push.publish(notification.tenantId(), notification.recipient(), notification.id(), notification.title(),
                    notification.link());
        } catch (RuntimeException failed) {
            LOG.warning("web push: the notice is in the bell but was not pushed ("
                    + failed.getClass().getSimpleName() + ")");
        }
    }

    @Override
    public List<Notification> list(String tenantId, String recipient, boolean unreadOnly, int limit) {
        return delegate.list(tenantId, recipient, unreadOnly, limit);
    }

    @Override
    public long countUnread(String tenantId, String recipient) {
        return delegate.countUnread(tenantId, recipient);
    }

    @Override
    public boolean markRead(String tenantId, String recipient, String notificationId, long nowEpochMs) {
        return delegate.markRead(tenantId, recipient, notificationId, nowEpochMs);
    }

    @Override
    public int markAllRead(String tenantId, String recipient, long nowEpochMs) {
        return delegate.markAllRead(tenantId, recipient, nowEpochMs);
    }
}
