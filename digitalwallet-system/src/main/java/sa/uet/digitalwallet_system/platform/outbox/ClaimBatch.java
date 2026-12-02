package sa.uet.digitalwallet_system.platform.outbox;

import java.util.List;

record ClaimBatch(List<OutboxReservation> reservations, int reclaimed, int expiredToDead) {
    ClaimBatch { reservations = List.copyOf(reservations); }
}
