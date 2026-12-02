package sa.uet.digitalwallet_system.platform.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import sa.uet.digitalwallet_system.notification.adapter.in.event.PaymentCompletedNotificationHandler;
import sa.uet.digitalwallet_system.payment.api.*;
import sa.uet.digitalwallet_system.platform.api.events.*;
import sa.uet.digitalwallet_system.platform.api.observability.CorrelationIdProvider;
import sa.uet.digitalwallet_system.platform.api.outbox.*;
import sa.uet.digitalwallet_system.platform.security.JwtTokenService;
import sa.uet.digitalwallet_system.platform.observability.OutboxWorkerMonitor;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.jwt.secret=c07-worker-inbox-integration-secret-0123456789",
        "app.outbox.worker.enabled=false",
        "management.server.port=0"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OutboxWorkerInboxIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("c07_worker").withUsername("test_user").withPassword("test_password");
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired JdbcOutboxWorkerStore store;
    @Autowired OutboxWorker worker;
    @Autowired PaymentCompletedNotificationHandler handler;
    @Autowired CorrelationIdProvider correlations;
    @Autowired PaymentCommandApi payments;
    @Autowired DeadEventReplayApi replay;
    @Autowired JwtTokenService tokens;
    @Autowired OutboxWorkerMonitor monitor;
    @LocalServerPort int port;
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach void seed() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM outbox_replay_audit");
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM idempotency_requests");
        jdbc.update("DELETE FROM transactions");
        jdbc.update("DELETE FROM linked_bank_accounts");
        jdbc.update("DELETE FROM wallets");
        jdbc.update("DELETE FROM users");
        jdbc.update("""
                INSERT INTO users(id,username,password_hash,full_name,email,role,created_at) VALUES
                (101,'source','hash','Source','source@example.com','ROLE_USER',UTC_TIMESTAMP()),
                (202,'target','hash','Target','target@example.com','ROLE_USER',UTC_TIMESTAMP()),
                (999,'admin','hash','Admin','admin@example.com','ROLE_ADMIN',UTC_TIMESTAMP())
                """);
        jdbc.update("""
                INSERT INTO wallets(id,user_id,wallet_number,balance,status,version,created_at,updated_at) VALUES
                (11,101,'SOURCE',1000,'ACTIVE',0,UTC_TIMESTAMP(),UTC_TIMESTAMP()),
                (22,202,'TARGET',500,'ACTIVE',0,UTC_TIMESTAMP(),UTC_TIMESTAMP())
                """);
        jdbc.update("""
                INSERT INTO linked_bank_accounts(id,wallet_id,bank_code,bank_name,account_number_masked,holder_name,status,linked_at) VALUES
                (31,11,'BANK','Bank','******1234','Source','ACTIVE',UTC_TIMESTAMP())
                """);
    }

    @Test @Order(1)
    void committedPaymentBecomesInboxAndReplayOrBusinessFailureCreatesNoDuplicate() {
        assertThat(monitor.health().getStatus()).isEqualTo(org.springframework.boot.health.contributor.Status.OUT_OF_SERVICE);
        PaymentReceipt receipt = payments.topup(101, "c07-success", new TopupInput(31, 100, null));
        assertThat(count("outbox_events")).isEqualTo(1);
        worker.pollOnce();
        assertThat(count("notifications")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events", String.class)).isEqualTo("DONE");

        PaymentReceipt replayed = payments.topup(101, "c07-success", new TopupInput(31, 100, null));
        assertThat(replayed.referenceCode()).isEqualTo(receipt.referenceCode());
        worker.pollOnce();
        assertThat(count("notifications")).isEqualTo(1);
        assertThatThrownBy(() -> payments.withdraw(101, "c07-failed", new WithdrawInput(31, 99_999, null)))
                .isInstanceOf(RuntimeException.class);
        assertThat(count("outbox_events")).isEqualTo(1);
        assertThat(count("notifications")).isEqualTo(1);
    }

    @Test @Order(2)
    void twoClaimersAreDisjointAndExpiredLeaseIsReclaimedWithTokenFencing() throws Exception {
        for (int index = 0; index < 20; index++) insertPending(event(PaymentEventType.TOPUP, index + 1));
        try (var executor = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            Callable<ClaimBatch> task = () -> { start.await(); return store.claim(10, Duration.ofSeconds(30), 5, UUID.randomUUID().toString()); };
            Future<ClaimBatch> first = executor.submit(task);
            Future<ClaimBatch> second = executor.submit(task);
            start.countDown();
            List<UUID> firstIds = first.get(5, TimeUnit.SECONDS).reservations().stream().map(OutboxReservation::eventId).toList();
            List<UUID> secondIds = second.get(5, TimeUnit.SECONDS).reservations().stream().map(OutboxReservation::eventId).toList();
            assertThat(Collections.disjoint(firstIds, secondIds)).isTrue();
            Set<UUID> ids = new HashSet<>(firstIds);
            ids.addAll(secondIds);
            ids.addAll(store.claim(20, Duration.ofSeconds(30), 5, "worker-third").reservations().stream().map(OutboxReservation::eventId).toList());
            assertThat(ids).hasSize(20);
        }

        jdbc.update("DELETE FROM outbox_events");
        PaymentCompletedV1 event = event(PaymentEventType.TOPUP, 50);
        insertPending(event);
        OutboxReservation stale = store.claim(1, Duration.ofSeconds(30), 5, "worker-old").reservations().getFirst();
        jdbc.update("UPDATE outbox_events SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE event_id=?", event.eventId().toString());
        OutboxReservation current = store.claim(1, Duration.ofSeconds(30), 5, "worker-new").reservations().getFirst();
        assertThat(current.token()).isNotEqualTo(stale.token());
        assertThat(store.activate(stale, Duration.ofSeconds(30), 5)).isEmpty();
        OutboxClaim activated = store.activate(current, Duration.ofSeconds(30), 5).orElseThrow();
        assertThat(store.process(activated, Map.of(handler.eventType(), handler), correlations)).isTrue();
        assertThat(count("notifications")).isEqualTo(1);
    }

    @Test @Order(3)
    void insertThenFaultRollsBackInboxAndDoneBeforeRetry() {
        PaymentCompletedV1 event = event(PaymentEventType.TOPUP, 60);
        insertPending(event);
        OutboxReservation reservation = store.claim(1, Duration.ofSeconds(30), 5, "fault-worker").reservations().getFirst();
        OutboxClaim claim = store.activate(reservation, Duration.ofSeconds(30), 5).orElseThrow();
        EventHandlerPort faulty = new EventHandlerPort() {
            @Override public String eventType() { return PaymentCompletedV1.EVENT_TYPE; }
            @Override public void handle(EventEnvelope envelope) { handler.handle(envelope); throw new IllegalStateException("fault after insert"); }
        };
        assertThatThrownBy(() -> store.process(claim, Map.of(faulty.eventType(), faulty), correlations))
                .isInstanceOf(IllegalStateException.class);
        assertThat(count("notifications")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events", String.class)).isEqualTo("CLAIMED");
        assertThat(store.fail(claim, 5, Duration.ZERO, "handler_failed:IllegalStateException"))
                .isEqualTo(FailureTransition.RETRY_SCHEDULED);
        worker.pollOnce();
        assertThat(count("notifications")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events", String.class)).isEqualTo("DONE");
    }

    @Test @Order(4)
    void poisonMovesToDeadDoesNotBlockValidEventAndConcurrentAdminReplayIsAuditedOnce() throws Exception {
        PaymentCompletedV1 poison = event(PaymentEventType.TOPUP, 70);
        insertPending(poison);
        jdbc.update("UPDATE outbox_events SET payload=JSON_OBJECT('invalid',true) WHERE event_id=?", poison.eventId().toString());
        PaymentCompletedV1 valid = event(PaymentEventType.TOPUP, 71);
        insertPending(valid);
        for (int attempt = 1; attempt <= 5; attempt++) {
            worker.pollOnce();
            jdbc.update("UPDATE outbox_events SET next_attempt_at=UTC_TIMESTAMP(6) WHERE event_id=? AND status='PENDING'", poison.eventId().toString());
        }
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE event_id=?", String.class, poison.eventId().toString())).isEqualTo("DEAD");
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE event_id=?", String.class, valid.eventId().toString())).isEqualTo("DONE");
        assertThat(count("notifications")).isEqualTo(1);

        authenticate(999, "ROLE_USER");
        assertThatThrownBy(() -> replay.replay(poison.eventId())).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        int successfulReplays = 0;
        try (var executor = Executors.newFixedThreadPool(2)) {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> attempts = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                attempts.add(executor.submit(() -> {
                    authenticate(999, "ROLE_ADMIN");
                    ready.countDown();
                    start.await();
                    try {
                        replay.replay(poison.eventId());
                        return true;
                    } catch (IllegalStateException alreadyReplayed) {
                        return false;
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Boolean> attempt : attempts) if (attempt.get(10, TimeUnit.SECONDS)) successfulReplays++;
        }
        assertThat(successfulReplays).isEqualTo(1);
        assertThat(count("outbox_replay_audit")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE event_id=?", String.class, poison.eventId().toString())).isEqualTo("PENDING");
        authenticate(999, "ROLE_ADMIN");
        assertThatThrownBy(() -> replay.replay(poison.eventId())).isInstanceOf(IllegalStateException.class);
        assertThat(count("outbox_replay_audit")).isEqualTo(1);
    }

    @Test @Order(5)
    void inboxApiIsAuthenticatedActorScopedAndUsesStableBoundedCursor() throws Exception {
        for (int index = 0; index < 4; index++) {
            PaymentCompletedV1 event = event(PaymentEventType.TOPUP, 80 + index);
            insertPending(event); worker.pollOnce();
        }
        PaymentCompletedV1 foreign = eventForTarget(90);
        insertPending(foreign); worker.pollOnce();
        assertThat(get(null, null).statusCode()).isIn(401, 403);
        HttpResponse<String> first = get(token(101), "?limit=2");
        assertThat(first.statusCode()).isEqualTo(200);
        var firstJson = json.readTree(first.body()).path("data");
        assertThat(firstJson.path("items")).hasSize(2);
        assertThat(firstJson.path("hasMore").asBoolean()).isTrue();
        String cursor = firstJson.path("nextCursor").asText();
        HttpResponse<String> second = get(token(101), "?limit=2&cursor=" + java.net.URLEncoder.encode(cursor, java.nio.charset.StandardCharsets.UTF_8));
        assertThat(second.statusCode()).isEqualTo(200);
        Set<String> ids = new HashSet<>();
        firstJson.path("items").forEach(item -> ids.add(item.path("id").asText()));
        json.readTree(second.body()).path("data").path("items").forEach(item -> ids.add(item.path("id").asText()));
        assertThat(ids).hasSize(4);
        assertThat(first.body()).doesNotContain(foreign.eventId().toString());
        assertThat(get(token(202), "?cursor=" + java.net.URLEncoder.encode(cursor, java.nio.charset.StandardCharsets.UTF_8)).statusCode()).isEqualTo(400);
        assertThat(get(token(101), "?limit=101").statusCode()).isEqualTo(400);
    }

    @Test @Order(6)
    void retryBackoffIsBoundedAndDispatchPlanDoesNotScanDoneHistory() {
        for (int attempt = 1; attempt <= 5; attempt++) {
            Duration delay = worker.retryDelay(new OutboxClaim(UUID.randomUUID(), UUID.randomUUID(), attempt));
            long expectedBase = 1L << Math.min(3, attempt - 1);
            assertThat(delay).isBetween(Duration.ofSeconds(expectedBase),
                    Duration.ofSeconds(expectedBase).plusMillis(250));
        }

        List<Object[]> done = new ArrayList<>();
        for (int index = 0; index < 5_000; index++) {
            done.add(new Object[]{UUID.randomUUID().toString(), 90_000L + index,
                    "{\"eventId\":\"" + UUID.randomUUID() + "\"}"});
        }
        jdbc.batchUpdate("""
                INSERT INTO outbox_events(event_id,aggregate_type,aggregate_id,event_type,schema_version,payload,
                    status,attempts,next_attempt_at,created_at,processed_at)
                VALUES (?,'PAYMENT',?,'payment.completed.v1',1,CAST(? AS JSON),'DONE',1,
                    UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, done);
        insertPending(event(PaymentEventType.TOPUP, 999));

        Map<String, Object> plan = jdbc.queryForMap("""
                EXPLAIN SELECT event_id,status,attempts FROM outbox_events
                WHERE (status='PENDING' AND next_attempt_at<=UTC_TIMESTAMP(6))
                   OR (status='CLAIMED' AND lease_until<=UTC_TIMESTAMP(6))
                ORDER BY created_at,event_id LIMIT 50 FOR UPDATE SKIP LOCKED
                """);
        assertThat(plan.get("type")).isNotEqualTo("ALL");
        assertThat(String.valueOf(plan.get("key")))
                .isIn("idx_outbox_dispatch", "idx_outbox_lease", "idx_outbox_dispatch,idx_outbox_lease");
        assertThat(((Number) plan.get("rows")).longValue()).isLessThan(5_000);
    }

    @Test @Order(7)
    void queuedTailEventDoesNotSpendAttemptWhenEarlierHandlerOutlivesLease() throws Exception {
        PaymentCompletedV1 blocker = event(PaymentEventType.TOPUP, 1_001);
        PaymentCompletedV1 tail = event(PaymentEventType.TOPUP, 1_002);
        insertPending(blocker);
        insertPending(tail);
        jdbc.update("UPDATE outbox_events SET created_at=UTC_TIMESTAMP(6)-INTERVAL 2 SECOND WHERE event_id=?",
                blocker.eventId().toString());
        jdbc.update("UPDATE outbox_events SET created_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE event_id=?",
                tail.eventId().toString());
        ClaimBatch batch = store.claim(2, Duration.ofMillis(100), 5, "slow-batch-worker");
        assertThat(batch.reservations()).hasSize(2);
        assertThat(batch.reservations()).extracting(OutboxReservation::eventId)
                .containsExactly(blocker.eventId(), tail.eventId());

        AtomicInteger tailCalls = new AtomicInteger();
        EventHandlerPort slowFirst = new EventHandlerPort() {
            @Override public String eventType() { return PaymentCompletedV1.EVENT_TYPE; }
            @Override public void handle(EventEnvelope envelope) {
                if (envelope.eventId().equals(blocker.eventId())) {
                    try { Thread.sleep(150); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
                } else {
                    tailCalls.incrementAndGet();
                }
            }
        };
        OutboxClaim blockerAttempt = store.activate(batch.reservations().getFirst(), Duration.ofMillis(100), 5).orElseThrow();
        assertThat(store.process(blockerAttempt, Map.of(slowFirst.eventType(), slowFirst), correlations)).isTrue();
        assertThat(store.activate(batch.reservations().getLast(), Duration.ofMillis(100), 5)).isEmpty();

        assertThat(tailCalls).hasValue(0);
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE event_id=?", Integer.class,
                tail.eventId().toString())).isZero();

        for (int expiredReservation = 0; expiredReservation < 6; expiredReservation++) {
            OutboxReservation queued = store.claim(1, Duration.ofMillis(100), 5,
                    "never-started-" + expiredReservation).reservations().getFirst();
            jdbc.update("UPDATE outbox_events SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE event_id=?",
                    tail.eventId().toString());
            assertThat(store.activate(queued, Duration.ofMillis(100), 5)).isEmpty();
            assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE event_id=?", Integer.class,
                    tail.eventId().toString())).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE event_id=?", String.class,
                    tail.eventId().toString())).isEqualTo("CLAIMED");
        }

        EventHandlerPort failingTail = new EventHandlerPort() {
            @Override public String eventType() { return PaymentCompletedV1.EVENT_TYPE; }
            @Override public void handle(EventEnvelope envelope) {
                tailCalls.incrementAndGet();
                throw new IllegalStateException("real handler failure");
            }
        };
        for (int expectedAttempt = 1; expectedAttempt <= 4; expectedAttempt++) {
            OutboxReservation queued = store.claim(1, Duration.ofSeconds(30), 5,
                    "real-failure-" + expectedAttempt).reservations().getFirst();
            OutboxClaim attempt = store.activate(queued, Duration.ofSeconds(30), 5).orElseThrow();
            assertThat(attempt.attempt()).isEqualTo(expectedAttempt);
            assertThatThrownBy(() -> store.process(attempt, Map.of(failingTail.eventType(), failingTail), correlations))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(store.fail(attempt, 5, Duration.ZERO, "handler_failed:IllegalStateException"))
                    .isEqualTo(FailureTransition.RETRY_SCHEDULED);
        }
        OutboxReservation finalReservation = store.claim(1, Duration.ofSeconds(30), 5,
                "final-success").reservations().getFirst();
        OutboxClaim finalAttempt = store.activate(finalReservation, Duration.ofSeconds(30), 5).orElseThrow();
        EventHandlerPort successfulTail = new EventHandlerPort() {
            @Override public String eventType() { return PaymentCompletedV1.EVENT_TYPE; }
            @Override public void handle(EventEnvelope envelope) { tailCalls.incrementAndGet(); handler.handle(envelope); }
        };
        assertThat(finalAttempt.attempt()).isEqualTo(5);
        assertThat(store.process(finalAttempt, Map.of(successfulTail.eventType(), successfulTail), correlations)).isTrue();
        assertThat(tailCalls).hasValue(5);
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE event_id=?", String.class,
                tail.eventId().toString())).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE event_id=?", Integer.class,
                tail.eventId().toString())).isEqualTo(5);
        assertThat(count("notifications")).isEqualTo(1);
    }

    @Test @Order(8)
    void crashAfterHandlerStartsConsumesAttemptAndStaleTokenCannotComplete() {
        PaymentCompletedV1 event = event(PaymentEventType.TOPUP, 1_003);
        insertPending(event);
        OutboxReservation firstReservation = store.claim(1, Duration.ofSeconds(30), 5,
                "crash-after-start").reservations().getFirst();
        OutboxClaim firstAttempt = store.activate(firstReservation, Duration.ofSeconds(30), 5).orElseThrow();
        AtomicInteger calls = new AtomicInteger();
        EventHandlerPort crashing = new EventHandlerPort() {
            @Override public String eventType() { return PaymentCompletedV1.EVENT_TYPE; }
            @Override public void handle(EventEnvelope envelope) { calls.incrementAndGet(); throw new IllegalStateException("worker crashed"); }
        };
        assertThatThrownBy(() -> store.process(firstAttempt, Map.of(crashing.eventType(), crashing), correlations))
                .isInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(1);
        jdbc.update("UPDATE outbox_events SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE event_id=?",
                event.eventId().toString());
        OutboxReservation recovered = store.claim(1, Duration.ofSeconds(30), 5,
                "recovery-worker").reservations().getFirst();
        assertThat(recovered.token()).isNotEqualTo(firstAttempt.token());
        assertThat(store.process(firstAttempt, Map.of(handler.eventType(), handler), correlations)).isFalse();
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE event_id=?", Integer.class,
                event.eventId().toString())).isEqualTo(1);
        OutboxClaim secondAttempt = store.activate(recovered, Duration.ofSeconds(30), 5).orElseThrow();
        assertThat(secondAttempt.attempt()).isEqualTo(2);
        assertThat(store.process(secondAttempt, Map.of(handler.eventType(), handler), correlations)).isTrue();
        assertThat(count("notifications")).isEqualTo(1);
    }

    private PaymentCompletedV1 event(PaymentEventType type, long sequence) {
        return PaymentCompletedV1.create(UUID.randomUUID(), 10_000 + sequence, UUID.randomUUID(), type, 100,
                type == PaymentEventType.TOPUP ? null : 11L, type == PaymentEventType.TOPUP ? null : 101L,
                type == PaymentEventType.WITHDRAW ? null : 11L, type == PaymentEventType.WITHDRAW ? null : 101L,
                Instant.now(), UUID.randomUUID().toString());
    }
    private PaymentCompletedV1 eventForTarget(long sequence) {
        return PaymentCompletedV1.create(UUID.randomUUID(), 10_000 + sequence, UUID.randomUUID(), PaymentEventType.TOPUP, 100,
                null, null, 22L, 202L, Instant.now(), UUID.randomUUID().toString());
    }
    private void insertPending(PaymentCompletedV1 event) {
        try {
            jdbc.update("""
                    INSERT INTO outbox_events(event_id,aggregate_type,aggregate_id,event_type,schema_version,payload,
                        status,attempts,next_attempt_at,created_at)
                    VALUES (?,'PAYMENT',?,?,?,CAST(? AS JSON),'PENDING',0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                    """, event.eventId().toString(), event.transactionId(), event.eventType(), event.schemaVersion(), json.writeValueAsString(event));
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    private void authenticate(long actor, String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null, List.of(new SimpleGrantedAuthority(role))));
    }
    private String token(long actor) { return tokens.issue(actor, "test", "ROLE_USER").value(); }
    private HttpResponse<String> get(String token, String query) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v2/notifications" + (query == null ? "" : query))).GET();
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }
}
