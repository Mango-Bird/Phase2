package sa.uet.digitalwallet_system.reconciliation.adapter.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;
import lombok.extern.slf4j.Slf4j;
import sa.uet.digitalwallet_system.reconciliation.api.*;
import sa.uet.digitalwallet_system.reconciliation.application.port.out.ReconciliationObservationPort;

@Component
@Slf4j
public class ReconciliationTelemetry implements ReconciliationObservationPort {
    private final Map<ReconciliationStatus, Counter> runs = new EnumMap<>(ReconciliationStatus.class);
    private final Map<FindingType, Counter> findings = new EnumMap<>(FindingType.class);
    private final Timer duration;

    public ReconciliationTelemetry(MeterRegistry registry) {
        for (var status : ReconciliationStatus.values()) runs.put(status, Counter.builder("digitalwallet.reconciliation.runs")
                .description("Reconciliation runs by bounded result")
                .tag("result", status.name().toLowerCase(Locale.ROOT)).register(registry));
        for (var type : FindingType.values()) findings.put(type, Counter.builder("digitalwallet.reconciliation.findings")
                .description("Persisted reconciliation findings by bounded type")
                .tag("type", type.name().toLowerCase(Locale.ROOT)).register(registry));
        duration = Timer.builder("digitalwallet.reconciliation.duration").description("Reconciliation execution duration").register(registry);
    }

    @Override public void runFinished(ReconciliationStatus status, Duration elapsed) {
        try {
            runs.get(status).increment(); duration.record(elapsed);
        } catch (RuntimeException ignored) {
            log.warn("Reconciliation run telemetry unavailable");
        }
    }
    @Override public void finding(FindingType type) {
        try {
            findings.get(type).increment();
        } catch (RuntimeException ignored) {
            log.warn("Reconciliation finding telemetry unavailable");
        }
    }
}
