package sa.uet.digitalwallet_system.platform.outbox;

import java.util.UUID;

record OutboxClaim(UUID eventId, UUID token, int attempt) { }
