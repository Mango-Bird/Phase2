package sa.uet.digitalwallet_system.payment;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.dao.OptimisticLockingFailureException;
import sa.uet.digitalwallet_system.payment.application.port.out.*;
import sa.uet.digitalwallet_system.payment.api.PaymentOperation;
import io.micrometer.core.instrument.MeterRegistry;
import ch.qos.logback.classic.*;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import java.net.URI;
import java.net.http.*;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class PaymentSecurityObservabilityIntegrationTest extends PaymentDatabaseHttpTestSupport {
    static final String PRIVATE="PRIVATE_C09_PASSWORD_BANK_ACCOUNT";
    static final String KEY="PRIVATE_IDEMPOTENCY_KEY";
    @MockitoSpyBean SaveTransactionPort history;
    @MockitoSpyBean PaymentObservationPort observations;
    @Autowired MeterRegistry registry;
    @jakarta.persistence.PersistenceContext jakarta.persistence.EntityManager entityManager;
    SaveTransactionPort historyTarget;
    PaymentObservationPort observationTarget;
    final Map<Logger,Level> levels=new LinkedHashMap<>();
    final ListAppender<ILoggingEvent> logs=new ListAppender<>() {
        @Override protected void append(ILoggingEvent event) { event.prepareForDeferredProcessing();super.append(event); }
    };
    @BeforeEach void capture() {
        historyTarget=AopTestUtils.getUltimateTargetObject(history);observationTarget=AopTestUtils.getUltimateTargetObject(observations);
        logs.start();
        for(String name:List.of("sa.uet.digitalwallet_system.payment.adapter.observability.PaymentTelemetry",
                "sa.uet.digitalwallet_system.platform.adapter.web.handler.GlobalExceptionHandler",
                "sa.uet.digitalwallet_system.platform.security.JwtAuthenticationFilter")) {
            var logger=(Logger)LoggerFactory.getLogger(name);levels.put(logger,logger.getLevel());logger.addAppender(logs);logger.setLevel(Level.DEBUG);
        }
    }
    @AfterEach void detach() { levels.forEach((logger,level) -> { logger.detachAppender(logs);logger.setLevel(level); });logs.stop(); }
    String formatted() { return logs.list.stream().map(ILoggingEvent::getFormattedMessage).collect(java.util.stream.Collectors.joining("\n")); }
    HttpResponse<String> request(String method,String path,String auth,String correlation,String key,String body) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).timeout(java.time.Duration.ofSeconds(45)).header("X-Correlation-ID",correlation);
        if(auth!=null) builder.header("Authorization","Bearer "+auth);
        if(key!=null) builder.header("Idempotency-Key",key);
        if(body!=null) builder.header("Content-Type","application/json");
        return HTTP.send(builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    void correlatedError(HttpResponse<String> response,int status,String correlation) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("X-Correlation-ID")).contains(correlation);
        assertThat(JSON.readTree(response.body()).path("traceId").asText()).isEqualTo(correlation);
        assertThat(response.body()).doesNotContain(PRIVATE,KEY,"SELECT password","IllegalStateException");
    }
    double counter(String signal) { return registry.get("digitalwallet.payment.events").tags("operation","topup","event",signal).counter().count(); }
    @Test void unexpectedFailureIsRedactedCorrelatedAndRolledBack() throws Exception {
        doThrow(new IllegalStateException("SELECT password "+PRIVATE,new RuntimeException("Bearer "+PRIVATE))).when(historyTarget).save(any());
        String correlation=UUID.randomUUID().toString();String auth=token(101);
        var response=request("POST","/api/v1/transactions/topup",auth,correlation,KEY,TOPUP);
        correlatedError(response,500,correlation);
        assertThat(JSON.readTree(response.body()).path("message").asText()).isEqualTo("Internal server error");
        assertThat(JSON.readTree(response.body()).path("code").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(formatted()).contains("request_failed","traceId="+correlation,"IllegalStateException","RuntimeException")
                .doesNotContain(PRIVATE,KEY,auth,"SELECT password");
        var failure=logs.list.stream().filter(e -> e.getFormattedMessage().startsWith("request_failed")).findFirst().orElseThrow();
        assertThat(failure.getThrowableProxy()).isNull();assertThat(failure.getMDCPropertyMap()).containsEntry("correlationId",correlation);
        assertThat(balance(11)).isEqualTo(1000);assertThat(count("transactions")).isZero();assertThat(count("idempotency_requests")).isZero();assertThat(count("outbox_events")).isZero();
    }
    @Test void realJpaMysqlConstraintMessageIsSuppressedByHibernate7LoggerDefaults() throws Exception {
        String marker="C09_PRIVATE_DUPLICATE_REFERENCE";
        var rawFailure=new java.util.concurrent.atomic.AtomicReference<java.sql.SQLException>();
        doAnswer(call -> {
            try {
                for(int i=0;i<2;i++) {
                    var row=new sa.uet.digitalwallet_system.payment.adapter.out.persistence.entity.TransactionJpaEntity();
                    row.setReferenceCode(marker);row.setType("TOPUP");row.setTargetWalletId(11L);
                    row.setLinkedBankAccountId(31L);row.setAmount(100L);row.setCreatedAt(java.time.LocalDateTime.now());
                    entityManager.persist(row);entityManager.flush();
                }
                throw new AssertionError("Expected real MySQL unique constraint violation");
            } catch(RuntimeException failure) {
                for(Throwable cause=failure;cause!=null;cause=cause.getCause())
                    if(cause instanceof java.sql.SQLException sql) rawFailure.set(sql);
                throw failure;
            }
        }).when(historyTarget).save(any());
        var root=(Logger)LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        var categories=List.of((Logger)LoggerFactory.getLogger("org.hibernate.orm.jdbc.error"),
                (Logger)LoggerFactory.getLogger("org.hibernate.orm.jdbc.warn"));
        var original=categories.stream().map(Logger::getLevel).toList();
        assertThat(original).containsExactly(Level.OFF,Level.OFF);
        root.addAppender(logs);
        try {
            // Positive control: the real dependency emits the private duplicate value when enabled.
            categories.forEach(logger -> logger.setLevel(Level.WARN));
            assertThat(send(port,101,"topup","constraint-control",TOPUP).statusCode()).isEqualTo(500);
            assertThat((Throwable)rawFailure.get()).isNotNull();
            assertThat(rawFailure.get().getErrorCode()).isEqualTo(1062);
            assertThat(rawFailure.get().getSQLState()).isEqualTo("23000");
            assertThat(rawFailure.get().getMessage()).contains(marker);
            assertThat(logs.list).anySatisfy(event -> {
                assertThat(event.getLoggerName()).isEqualTo("org.hibernate.orm.jdbc.error");
                assertThat(event.getFormattedMessage()).contains(marker);
            });
            logs.list.clear();rawFailure.set(null);
            for(int i=0;i<categories.size();i++) categories.get(i).setLevel(original.get(i));
            String correlation=UUID.randomUUID().toString();
            var response=request("POST","/api/v1/transactions/topup",token(101),correlation,"constraint-private",TOPUP);
            correlatedError(response,500,correlation);
            assertThat((Throwable)rawFailure.get()).isNotNull();
            assertThat(rawFailure.get().getErrorCode()).isEqualTo(1062);
            assertThat(rawFailure.get().getMessage()).contains(marker);
            assertThat(response.body()).doesNotContain(marker,"Duplicate entry");
            assertThat(formatted()).contains("request_failed","state=23000","vendor=1062")
                    .doesNotContain(marker,"Duplicate entry");
            assertThat(logs.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
            assertThat(balance(11)).isEqualTo(1000);
            assertThat(count("transactions")).isZero();assertThat(count("idempotency_requests")).isZero();
            assertThat(count("outbox_events")).isZero();
        } finally {
            root.detachAppender(logs);
            for(int i=0;i<categories.size();i++) categories.get(i).setLevel(original.get(i));
        }
    }
    @Test void retryReplayAndEventLogsUseOneCorrelationWithBoundedMetricTags() throws Exception {
        var baseline=new HashMap<String,Double>();
        for(var signal:PaymentObservationPort.Signal.values()) baseline.put(signal.name().toLowerCase(Locale.ROOT),counter(signal.name().toLowerCase(Locale.ROOT)));
        var attempts=new AtomicInteger();
        doAnswer(call -> { call.callRealMethod();if(attempts.incrementAndGet()==1) throw new OptimisticLockingFailureException(PRIVATE);return null; })
                .when(storeTarget).complete(eq(101L),eq(PaymentOperation.TOPUP),eq(KEY),anyLong(),anyString(),anyString());
        String correlation=UUID.randomUUID().toString();String auth=token(101);
        String body="{\"linkedBankAccountId\":31,\"amount\":100,\"description\":\""+PRIVATE+"\"}";
        var original=request("POST","/api/v1/transactions/topup",auth,correlation,KEY,body);assertThat(original.statusCode()).isEqualTo(200);
        String payload=jdbc.queryForObject("SELECT payload FROM outbox_events",String.class);var event=JSON.readTree(payload);
        assertThat(event.path("correlationId").asText()).isEqualTo(correlation);oneEffect(1100);
        var committed=logs.list.stream().filter(e -> e.getFormattedMessage().startsWith("payment_event_committed")).toList();
        assertThat(committed).hasSize(1);assertThat(committed.getFirst().getFormattedMessage()).contains(event.path("eventId").asText(),event.path("referenceCode").asText(),correlation);
        assertThat(logs.list).allSatisfy(e -> assertThat(e.getMDCPropertyMap()).containsEntry("correlationId",correlation));
        String replayCorrelation=UUID.randomUUID().toString();
        var replay=request("POST","/api/v1/transactions/topup",auth,replayCorrelation,KEY,body);
        assertThat(replay.statusCode()).isEqualTo(200);assertThat(replay.body()).isEqualTo(original.body());
        assertThat(jdbc.queryForObject("SELECT payload FROM outbox_events",String.class)).isEqualTo(payload);oneEffect(1100);
        var expected=Map.of("attempt",3.0,"optimistic_conflict",1.0,"retry",1.0,"committed",1.0,"event_committed",1.0,"replay",1.0);
        for(var signal:baseline.keySet()) assertThat(counter(signal)-baseline.get(signal)).as(signal).isEqualTo(expected.getOrDefault(signal,0.0));
        assertThat(formatted()).contains("signal=REPLAY","correlationId="+replayCorrelation).doesNotContain(PRIVATE,KEY,auth);
        assertThat(registry.find("digitalwallet.payment.events").meters()).hasSize(27).allSatisfy(meter -> {
            assertThat(meter.getId().getTags()).allSatisfy(tag -> assertThat(tag.getKey()).isIn("operation","event"));
        });
    }
    @Test void observationFailuresCannotTurnACommitIntoAnError() throws Exception {
        doThrow(new IllegalStateException(PRIVATE)).when(observationTarget).signal(any(),any());
        doThrow(new IllegalStateException(PRIVATE)).when(observationTarget).committedEvent(any(),any(),any(),anyString());
        assertThat(send(port,101,"topup",KEY,TOPUP).statusCode()).isEqualTo(200);oneEffect(1100);
        assertThat(formatted()).doesNotContain(PRIVATE);
    }
    String signed(String subject,String secret,Instant expiry) {
        return io.jsonwebtoken.Jwts.builder().subject(subject).claim("username",PRIVATE).claim("role","ROLE_USER")
                .expiration(Date.from(expiry)).signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
    }
    @Test void invalidJwtAndMissingIdentityAre401WithoutSensitiveDiagnosticsOrTraceMismatch() throws Exception {
        String secret="c04-two-instance-test-only-signing-secret-0123456789";
        var tokens=new ArrayList<String>();tokens.add(PRIVATE);
        tokens.add(signed("101",secret,Instant.now().minusSeconds(60)));
        tokens.add(signed("101","different-signing-secret-0123456789abcdef",Instant.now().plusSeconds(60)));
        for(String subject:Arrays.asList(null,"not-a-number","0","-1")) tokens.add(signed(subject,secret,Instant.now().plusSeconds(60)));
        for(String auth:tokens) {
            String correlation=UUID.randomUUID().toString();var response=request("GET","/api/v2/transactions",auth,correlation,null,null);
            correlatedError(response,401,correlation);assertThat(formatted()).doesNotContain(auth,PRIVATE);
        }
        var missing=request("GET","/api/v2/transactions",null,PRIVATE,null,null);
        String generated=missing.headers().firstValue("X-Correlation-ID").orElseThrow();UUID.fromString(generated);
        correlatedError(missing,401,generated);assertThat(formatted()).doesNotContain(PRIVATE);
    }
    @Test void foreignReferencesAndBankLinksAndActorSpoofingCannotCrossOwnership() throws Exception {
        var other=send(port,202,"topup","other-user","{\"linkedBankAccountId\":32,\"amount\":100}");assertThat(other.statusCode()).isEqualTo(200);
        String reference=JSON.readTree(other.body()).path("data").path("referenceCode").asText();
        String correlation=UUID.randomUUID().toString();
        correlatedError(request("GET","/api/v2/transactions/"+reference,token(101),correlation,null,null),404,correlation);
        var list=request("GET","/api/v2/transactions?walletId=22",token(101),correlation,null,null);
        assertThat(JSON.readTree(list.body()).path("data").path("items").isEmpty()).isTrue();
        correlatedError(request("POST","/api/v1/transactions/topup",token(101),correlation,KEY,"{\"linkedBankAccountId\":32,\"amount\":100}"),404,correlation);
        correlatedError(request("POST","/api/v1/transactions/topup",token(101),correlation,KEY,"{\"linkedBankAccountId\":31,\"amount\":100,\"actorUserId\":202}"),400,correlation);
        assertThat(balance(11)).isEqualTo(1000);assertThat(balance(22)).isEqualTo(600);assertThat(count("transactions")).isEqualTo(1);
    }
    @Test void framework404And405PreserveStatusAndCorrelation() throws Exception {
        String correlation=UUID.randomUUID().toString();
        correlatedError(request("GET","/api/v2/no-such-resource",token(101),correlation,null,null),404,correlation);
        var method=request("GET","/api/v1/auth/login",token(101),correlation,null,null);
        correlatedError(method,405,correlation);assertThat(method.headers().firstValue("Allow").orElseThrow()).contains("POST");
    }
    @Test void unclassified400AndAccessDenied403DoNotExposeExceptionMessages() throws Exception {
        for(var failure:List.of(new IllegalArgumentException(PRIVATE),new org.springframework.security.access.AccessDeniedException(PRIVATE))) {
            doThrow(failure).when(historyTarget).save(any());String correlation=UUID.randomUUID().toString();
            correlatedError(request("POST","/api/v1/transactions/topup",token(101),correlation,KEY,TOPUP),failure instanceof IllegalArgumentException?400:403,correlation);
            assertThat(balance(11)).isEqualTo(1000);assertThat(count("outbox_events")).isZero();reset(historyTarget);
        }
        assertThat(formatted()).doesNotContain(PRIVATE,KEY);
    }
}
