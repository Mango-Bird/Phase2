package sa.uet.digitalwallet_system.platform.outbox;

import java.util.UUID;

record OutboxReservation(UUID eventId, UUID token, int nextAttempt) { }
