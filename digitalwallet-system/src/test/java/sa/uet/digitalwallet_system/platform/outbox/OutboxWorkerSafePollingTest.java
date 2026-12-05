package sa.uet.digitalwallet_system.platform.outbox;

import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import sa.uet.digitalwallet_system.platform.api.observability.CorrelationIdProvider;
import sa.uet.digitalwallet_system.platform.api.observability.OutboxWorkerObserver;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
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
                false, 1, 50, Duration.ofSeconds(30), Duration.ofMillis(100), Duration.ofSeconds(1), 5,
                Duration.ZERO, "qa05-worker");

        worker.pollOnceSafely();
        worker.pollOnceSafely();

        verify(store, times(2)).claim(50, Duration.ofSeconds(30), 5, "qa05-worker");
        verify(observer).pollFailed(OutboxWorkerObserver.FailureReason.DB_ERROR);
        verify(observer).pollSucceeded();
        verifyNoMoreInteractions(observer);
    }

    @Test
    void emptyBacklogUsesIdleDatabasePollIntervalAndLifecycleStopsScheduler() throws Exception {
        JdbcOutboxWorkerStore store = mock(JdbcOutboxWorkerStore.class);
        OutboxWorkerObserver observer = mock(OutboxWorkerObserver.class);
        CorrelationIdProvider correlationIds = mock(CorrelationIdProvider.class);
        AtomicInteger claims = new AtomicInteger();
        when(store.claim(50, Duration.ofSeconds(30), 5, "idle-worker")).thenAnswer(ignored -> {
            claims.incrementAndGet();
            return new ClaimBatch(List.of(), 0, 0);
        });
        OutboxWorker worker = new OutboxWorker(store, List.of(), observer, correlationIds,
                true, 1, 50, Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMillis(250), 5,
                Duration.ZERO, "idle-worker");

        long started = System.nanoTime();
        worker.start();
        try {
            long deadline = started + TimeUnit.SECONDS.toNanos(2);
            while (claims.get() < 2 && System.nanoTime() < deadline) TimeUnit.MILLISECONDS.sleep(10);
        } finally {
            worker.stop();
        }

        assertThat(claims.get()).isEqualTo(2);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(200));
        assertThat(worker.isRunning()).isFalse();
    }
}
