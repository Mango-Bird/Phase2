package sa.uet.digitalwallet_system.payment.adapter.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import sa.uet.digitalwallet_system.payment.api.PaymentOperation;
import sa.uet.digitalwallet_system.payment.application.port.out.PaymentObservationPort;
import sa.uet.digitalwallet_system.platform.api.observability.CorrelationIdProvider;
import java.util.*;

@Component @Slf4j
public class PaymentTelemetry implements PaymentObservationPort {
    private final Map<PaymentOperation,Map<Signal,Counter>> counters=new EnumMap<>(PaymentOperation.class);
    private final CorrelationIdProvider correlations;
    public PaymentTelemetry(MeterRegistry registry,CorrelationIdProvider correlations) {
        this.correlations=correlations;
        for(var operation:PaymentOperation.values()) {
            Map<Signal,Counter> values=new EnumMap<>(Signal.class);counters.put(operation,values);
            for(var signal:Signal.values()) values.put(signal,Counter.builder("digitalwallet.payment.events")
                    .description("Payment execution and committed-event signals; fixed enum tags only")
                    .tag("operation",operation.name().toLowerCase(Locale.ROOT)).tag("event",signal.name().toLowerCase(Locale.ROOT)).register(registry));
        }
    }
    @Override public void signal(PaymentOperation operation,Signal signal) {
        try {
            counters.get(operation).get(signal).increment();
            log.info("payment operation={} signal={} correlationId={}",operation,signal,correlations.currentOrCreate());
        } catch(RuntimeException ignored) { log.warn("Payment telemetry unavailable"); }
    }
    @Override public void committedEvent(PaymentOperation operation,UUID eventId,UUID reference,String correlation) {
        try {
            counters.get(operation).get(Signal.EVENT_COMMITTED).increment();
            log.info("payment_event_committed operation={} eventId={} referenceCode={} correlationId={}",operation,eventId,reference,correlation);
        } catch(RuntimeException ignored) { log.warn("Payment telemetry unavailable"); }
    }
}
