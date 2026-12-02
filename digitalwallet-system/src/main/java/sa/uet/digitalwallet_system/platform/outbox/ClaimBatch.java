package sa.uet.digitalwallet_system.platform.outbox;

import java.util.List;

record ClaimBatch(List<OutboxClaim> claims, int reclaimed, int expiredToDead) {
    ClaimBatch { claims = List.copyOf(claims); }
}
