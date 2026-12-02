package sa.uet.digitalwallet_system.notification.api;

import java.time.Instant;
import java.util.UUID;

public record NotificationView(long id, UUID eventId, UUID transactionReference,
                               NotificationKind kind, Instant createdAt) { }
