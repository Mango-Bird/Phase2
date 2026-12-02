package sa.uet.digitalwallet_system.platform.outbox;

import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import sa.uet.digitalwallet_system.platform.api.observability.CorrelationIdProvider;
import sa.uet.digitalwallet_system.platform.api.observability.OutboxWorkerObserver;

import java.time.Duration;
import java.util.List;

import static org.mockito.Mockito.*;

class OutboxWorkerSafePollingTest {

    @Test
    void transientClaimDeadlockDoesNotTerminateTheSafePollBoundary() {
        JdbcOutboxWorkerStore store = mock(JdbcOutboxWorkerStore.class);
        OutboxWorkerObserver observer = mock(OutboxWorkerObserver.class);
        CorrelationIdProvider correlationIds = mock(CorrelationIdProvider.class);
        when(store.claim(50, Duration.ofSeconds(30), 5, "qa05-worker"))
                .thenThrow(new CannotAcquireLockException("deadlock"))
                .thenReturn(new ClaimBatch(List.of(), 0, 0));
        OutboxWorker worker = new OutboxWorker(store, List.of(), observer, correlationIds,
                false, 50, Duration.ofSeconds(30), Duration.ofMillis(100), 5,
                Duration.ZERO, "qa05-worker");

        worker.pollOnceSafely();
        worker.pollOnceSafely();

        verify(store, times(2)).claim(50, Duration.ofSeconds(30), 5, "qa05-worker");
        verify(observer).pollFailed(OutboxWorkerObserver.FailureReason.DB_ERROR);
        verify(observer).pollSucceeded();
        verifyNoMoreInteractions(observer);
    }
}
