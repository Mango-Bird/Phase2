package sa.uet.digitalwallet_system.notification.application;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import sa.uet.digitalwallet_system.notification.api.*;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.UUID;

@Service
public class NotificationInboxService implements NotificationQueryApi {
    private final JdbcTemplate jdbc;

    public NotificationInboxService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    @Transactional(readOnly = true)
    public NotificationSlice inbox(long actorUserId, InboxQuery query) {
        if (actorUserId <= 0) throw new IllegalArgumentException("actorUserId must be positive");
        int limit = query == null ? 20 : query.effectiveLimit();
        var position = NotificationCursor.decode(query == null ? null : query.cursor(), actorUserId);
        String sql = """
                SELECT id, event_id, transaction_reference, kind, created_at
                FROM notifications
                WHERE recipient_id = ?
                """ + (position == null ? "" : " AND (created_at < ? OR (created_at = ? AND id < ?))") + """
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """;
        Object[] parameters = position == null
                ? new Object[]{actorUserId, limit + 1}
                : new Object[]{actorUserId, Timestamp.from(position.createdAt()), Timestamp.from(position.createdAt()), position.id(), limit + 1};
        var rows = jdbc.query(sql, (result, row) -> new NotificationView(
                result.getLong("id"), UUID.fromString(result.getString("event_id")),
                UUID.fromString(result.getString("transaction_reference")),
                NotificationKind.valueOf(result.getString("kind")), result.getTimestamp("created_at").toInstant()), parameters);
        boolean hasMore = rows.size() > limit;
        var items = new ArrayList<>(rows.subList(0, Math.min(limit, rows.size())));
        String next = null;
        if (hasMore && !items.isEmpty()) {
            var last = items.get(items.size() - 1);
            next = NotificationCursor.encode(actorUserId, last.createdAt(), last.id());
        }
        return new NotificationSlice(items, next, hasMore);
    }
}
