package sa.uet.digitalwallet_system.payment.application;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import sa.uet.digitalwallet_system.payment.domain.model.Transaction;
import sa.uet.digitalwallet_system.platform.api.events.PaymentCompletedV1;
import sa.uet.digitalwallet_system.platform.api.events.PaymentEventType;
import sa.uet.digitalwallet_system.platform.api.observability.CorrelationIdProvider;
import sa.uet.digitalwallet_system.platform.api.outbox.OutboxAppendPort;
import sa.uet.digitalwallet_system.wallet.api.PostingWallet;

import java.time.ZoneOffset;
import java.util.UUID;

/** Called only on the newly executed posting path, using its verified wallet snapshots. */
@Component
@RequiredArgsConstructor
public class PaymentEventPublisher {
    private final OutboxAppendPort outbox;
    private final CorrelationIdProvider correlationIds;
    private final sa.uet.digitalwallet_system.payment.application.port.out.PaymentObservationPort observations;

    public void append(Transaction transaction, PostingWallet source, PostingWallet target) {
        var event=PaymentCompletedV1.create(UUID.randomUUID(), transaction.getId(),
                UUID.fromString(transaction.getReferenceCode()), PaymentEventType.valueOf(transaction.getType()),
                transaction.getAmount(), source == null ? null : source.id(), source == null ? null : source.userId(),
                target == null ? null : target.id(), target == null ? null : target.userId(),
                transaction.getCreatedAt().toInstant(ZoneOffset.UTC), correlationIds.currentOrCreate());
        outbox.append(event);
        // Register only after mandatory append succeeded; rollbacks never emit committed-event diagnostics.
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        try { observations.committedEvent(sa.uet.digitalwallet_system.payment.api.PaymentOperation.valueOf(transaction.getType()),
                                event.eventId(),event.referenceCode(),event.correlationId()); }
                        catch(RuntimeException ignored) { /* A committed payment must survive diagnostic failures. */ }
                    }
                });
    }
}
