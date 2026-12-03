package sa.uet.digitalwallet_system.platform.outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import sa.uet.digitalwallet_system.platform.api.observability.CorrelationIdProvider;
import sa.uet.digitalwallet_system.platform.api.observability.OutboxWorkerObserver;
import sa.uet.digitalwallet_system.platform.api.outbox.EventHandlerPort;

import java.net.InetAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Component("outboxDeliveryWorker")
public final class OutboxWorker implements SmartLifecycle {
    private final JdbcOutboxWorkerStore store;
    private final Map<String, EventHandlerPort> handlers;
    private final OutboxWorkerObserver observer;
    private final CorrelationIdProvider correlationIds;
    private final boolean enabled;
    private final int concurrency;
    private final int batchSize;
    private final Duration lease;
    private final Duration pollInterval;
    private final Duration idlePollInterval;
    private final int maxAttempts;
    private final int jitterMillis;
    private final String owner;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile long nextDatabasePollNanos;
    private ScheduledExecutorService scheduler;

    public OutboxWorker(JdbcOutboxWorkerStore store, List<EventHandlerPort> handlers,
                        OutboxWorkerObserver observer, CorrelationIdProvider correlationIds,
                        @Value("${app.outbox.worker.enabled:false}") boolean enabled,
                        @Value("${app.outbox.worker.concurrency:8}") int concurrency,
                        @Value("${app.outbox.worker.batch-size:100}") int batchSize,
                        @Value("${app.outbox.worker.lease:30s}") Duration lease,
                        @Value("${app.outbox.worker.poll-interval:50ms}") Duration pollInterval,
                        @Value("${app.outbox.worker.idle-poll-interval:1s}") Duration idlePollInterval,
                        @Value("${app.outbox.worker.max-attempts:5}") int maxAttempts,
                        @Value("${app.outbox.worker.retry-jitter-max:250ms}") Duration jitterMax,
                        @Value("${app.outbox.worker.owner:}") String configuredOwner) {
        if (concurrency < 1 || concurrency > 32) throw new IllegalArgumentException("outbox concurrency must be 1..32");
        if (batchSize < 1 || batchSize > 1000) throw new IllegalArgumentException("outbox batch size must be 1..1000");
        if (lease.isZero() || lease.isNegative() || pollInterval.isZero() || pollInterval.isNegative()
                || idlePollInterval.isZero() || idlePollInterval.isNegative())
            throw new IllegalArgumentException("outbox lease and poll intervals must be positive");
        if (maxAttempts != 5) throw new IllegalArgumentException("outbox max attempts must remain 5 under contract v1");
        if (jitterMax.isNegative() || jitterMax.compareTo(Duration.ofMillis(250)) > 0)
            throw new IllegalArgumentException("outbox jitter must be 0..250ms");
        this.store = store;
        Map<String, EventHandlerPort> mapped = new HashMap<>();
        for (EventHandlerPort handler : handlers) {
            if (mapped.put(handler.eventType(), handler) != null) throw new IllegalStateException("duplicate event handler");
        }
        this.handlers = Map.copyOf(mapped);
        this.observer = observer;
        this.correlationIds = correlationIds;
        this.enabled = enabled;
        this.concurrency = concurrency;
        this.batchSize = batchSize;
        this.lease = lease;
        this.pollInterval = pollInterval;
        this.idlePollInterval = idlePollInterval;
        this.maxAttempts = maxAttempts;
        this.jitterMillis = Math.toIntExact(jitterMax.toMillis());
        this.owner = configuredOwner == null || configuredOwner.isBlank() ? defaultOwner() : configuredOwner;
    }

    @Override public void start() {
        if (!enabled || !running.compareAndSet(false, true)) return;
        nextDatabasePollNanos = 0;
        observer.loopStarted();
        AtomicInteger threadSequence = new AtomicInteger();
        scheduler = Executors.newScheduledThreadPool(concurrency, task -> {
            Thread thread = new Thread(task, "outbox-worker-" + threadSequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        for (int index = 0; index < concurrency; index++) {
            scheduler.scheduleWithFixedDelay(this::pollSafely, 0, pollInterval.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @Override public void stop() {
        if (!running.compareAndSet(true, false)) return;
        ScheduledExecutorService current = scheduler;
        if (current != null) {
            current.shutdownNow();
            try {
                if (!current.awaitTermination(Math.max(1, lease.toSeconds()), TimeUnit.SECONDS))
                    log.warn("outbox_worker_shutdown_timeout owner={}", owner);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        observer.loopStopped(true);
    }

    @Override public boolean isRunning() { return running.get(); }

    boolean pollOnce() {
        ClaimBatch batch = store.claim(batchSize, lease, maxAttempts, owner);
        repeat(batch.reclaimed(), OutboxWorkerObserver.EventResult.RECLAIMED);
        repeat(batch.expiredToDead(), OutboxWorkerObserver.EventResult.DEAD);
        for (OutboxReservation reservation : batch.reservations()) processOne(reservation);
        observer.pollSucceeded();
        return !batch.reservations().isEmpty() || batch.reclaimed() > 0 || batch.expiredToDead() > 0;
    }

    private void pollSafely() {
        if (!running.get()) return;
        long now = System.nanoTime();
        if (now < nextDatabasePollNanos) return;
        if (pollOnceSafely()) {
            nextDatabasePollNanos = 0;
        } else {
            nextDatabasePollNanos = System.nanoTime() + idlePollInterval.toNanos();
        }
    }

    boolean pollOnceSafely() {
        try {
            return pollOnce();
        } catch (DataAccessException failure) {
            observer.pollFailed(OutboxWorkerObserver.FailureReason.DB_ERROR);
            log.warn("outbox_poll_failed owner={} reason=db_error", owner);
            return true;
        } catch (RuntimeException failure) {
            observer.pollFailed(OutboxWorkerObserver.FailureReason.UNEXPECTED_ERROR);
            log.warn("outbox_poll_failed owner={} reason=unexpected type={}", owner, failure.getClass().getSimpleName());
            return true;
        }
    }

    private void processOne(OutboxReservation reservation) {
        Optional<OutboxClaim> activated = store.activate(reservation, lease, maxAttempts);
        if (activated.isEmpty()) return;
        OutboxClaim claim = activated.get();
        try {
            if (store.process(claim, handlers, correlationIds)) {
                observer.eventTransition(OutboxWorkerObserver.EventResult.DONE);
                log.info("outbox.event.processed eventId={} owner={}", claim.eventId(), owner);
            }
        } catch (RuntimeException failure) {
            String safe = safeError(failure);
            FailureTransition transition = store.fail(claim, maxAttempts, retryDelay(claim), safe);
            if (transition == FailureTransition.RETRY_SCHEDULED) {
                observer.eventTransition(OutboxWorkerObserver.EventResult.RETRY_SCHEDULED);
                log.warn("outbox.event.retry_scheduled eventId={} owner={} type={}", claim.eventId(), owner, failure.getClass().getSimpleName());
            } else if (transition == FailureTransition.DEAD) {
                observer.eventTransition(OutboxWorkerObserver.EventResult.DEAD);
                log.warn("outbox.event.dead eventId={} owner={} type={}", claim.eventId(), owner, failure.getClass().getSimpleName());
            }
        }
    }

    Duration retryDelay(OutboxClaim claim) {
        int baseSeconds = 1 << Math.min(3, Math.max(0, claim.attempt() - 1));
        int jitter = jitterMillis == 0 ? 0 : ThreadLocalRandom.current().nextInt(jitterMillis + 1);
        return Duration.ofSeconds(baseSeconds).plusMillis(jitter);
    }

    private void repeat(int count, OutboxWorkerObserver.EventResult result) {
        for (int index = 0; index < count; index++) observer.eventTransition(result);
    }

    private static String safeError(RuntimeException failure) {
        String value = "handler_failed:" + failure.getClass().getSimpleName();
        return value.length() <= 1000 ? value : value.substring(0, 1000);
    }

    private static String defaultOwner() {
        try { return InetAddress.getLocalHost().getHostName() + ":" + UUID.randomUUID(); }
        catch (Exception ignored) { return "worker:" + UUID.randomUUID(); }
    }
}
