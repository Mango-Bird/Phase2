package sa.uet.digitalwallet_system.payment.application.port.out;

import sa.uet.digitalwallet_system.payment.api.PaymentOperation;
import java.util.UUID;

/** Best-effort diagnostics only; implementations must not influence payment decisions or commits. */
public interface PaymentObservationPort {
    enum Signal { ATTEMPT, OPTIMISTIC_CONFLICT, DEADLOCK, RETRY, COMMITTED, REPLAY, REJECTED, EXHAUSTED, EVENT_COMMITTED }
    void signal(PaymentOperation operation,Signal signal);
    void committedEvent(PaymentOperation operation,UUID eventId,UUID referenceCode,String correlationId);
}
