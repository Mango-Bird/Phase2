package sa.uet.digitalwallet_system.platform.api.outbox;

import java.util.UUID;

/** Internal operations seam. C07-B deliberately exposes no public replay REST endpoint. */
public interface DeadEventReplayApi {
    void replay(UUID eventId);
}
