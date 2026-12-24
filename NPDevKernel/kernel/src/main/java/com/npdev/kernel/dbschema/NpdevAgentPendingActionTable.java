package com.npdev.kernel.dbschema;

import static com.npdev.kernel.dbschema.InternalColumnType.BIGINT;
import static com.npdev.kernel.dbschema.InternalColumnType.LARGE_TEXT;
import static com.npdev.kernel.dbschema.InternalColumnType.TEXT;

import java.util.List;

/**
 * The writes a chat assistant (Telegram/WhatsApp) holds until the person presses Confirm, kept in the database so
 * a restart or redeploy does not lose them. A row belongs to one chat user and one app user, lives a few minutes,
 * and is deleted by whoever answers it first. {@code payload} is the proposed write itself (JSON): no credential
 * and no file bytes, only the handle of an already uploaded file.
 */
public final class NpdevAgentPendingActionTable {
    public static final String NAME = "npdev_agent_pending_action";

    private NpdevAgentPendingActionTable() {
    }

    public static InternalTableDefinition definition() {
        return new InternalTableDefinition(
                NAME,
                List.of(
                        InternalColumnDefinition.required("confirm_id", TEXT),
                        InternalColumnDefinition.required("channel", TEXT),
                        InternalColumnDefinition.required("channel_user_id", TEXT),
                        InternalColumnDefinition.required("tenant_id", TEXT),
                        InternalColumnDefinition.required("username", TEXT),
                        InternalColumnDefinition.required("payload", LARGE_TEXT),
                        InternalColumnDefinition.required("expires_at_ms", BIGINT)
                ),
                InternalPrimaryKeyDefinition.of("confirm_id"),
                List.of()
        );
    }
}
