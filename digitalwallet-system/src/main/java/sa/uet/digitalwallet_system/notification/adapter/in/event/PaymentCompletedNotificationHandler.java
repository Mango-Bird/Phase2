package sa.uet.digitalwallet_system.notification.adapter.in.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import sa.uet.digitalwallet_system.notification.api.NotificationKind;
import sa.uet.digitalwallet_system.platform.api.events.PaymentCompletedV1;
import sa.uet.digitalwallet_system.platform.api.events.PaymentEventType;
import sa.uet.digitalwallet_system.platform.api.outbox.EventEnvelope;
import sa.uet.digitalwallet_system.platform.api.outbox.EventHandlerPort;
import sa.uet.digitalwallet_system.platform.api.outbox.OutboxWorkerJdbcPort;

@Component
public final class PaymentCompletedNotificationHandler implements EventHandlerPort {
    private static final String INSERT = """
            INSERT INTO notifications(event_id, recipient_id, channel, kind, transaction_reference, created_at)
            VALUES (?, ?, 'IN_APP', ?, ?, UTC_TIMESTAMP(6))
            ON DUPLICATE KEY UPDATE event_id = VALUES(event_id)
            """;
    private final OutboxWorkerJdbcPort jdbc;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    public PaymentCompletedNotificationHandler(OutboxWorkerJdbcPort jdbc) { this.jdbc = jdbc; }

    @Override public String eventType() { return PaymentCompletedV1.EVENT_TYPE; }

    @Override
    public void handle(EventEnvelope envelope) {
        try {
            PaymentCompletedV1 event = json.treeToValue(envelope.payload(), PaymentCompletedV1.class);
            if (!event.eventId().equals(envelope.eventId())) throw new IllegalArgumentException("payload event identity mismatch");
            if (event.type() == PaymentEventType.TOPUP) insert(event, event.targetUserId(), NotificationKind.TOPUP);
            else if (event.type() == PaymentEventType.WITHDRAW) insert(event, event.sourceUserId(), NotificationKind.WITHDRAW);
            else {
                insert(event, event.sourceUserId(), NotificationKind.TRANSFER_SENT);
                insert(event, event.targetUserId(), NotificationKind.TRANSFER_RECEIVED);
            }
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalArgumentException("invalid payment.completed.v1 payload", failure);
        }
    }

    private void insert(PaymentCompletedV1 event, Long recipient, NotificationKind kind) {
        if (recipient == null || recipient <= 0) throw new IllegalArgumentException("event recipient is invalid");
        jdbc.update(INSERT, event.eventId().toString(), recipient, kind.name(), event.referenceCode().toString());
    }
}
