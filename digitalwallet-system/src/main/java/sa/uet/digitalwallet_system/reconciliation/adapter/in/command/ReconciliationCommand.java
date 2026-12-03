package sa.uet.digitalwallet_system.reconciliation.adapter.in.command;

import tools.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;
import sa.uet.digitalwallet_system.reconciliation.api.*;

/** Opt-in, process-level operations command. No reconciliation HTTP endpoint is exposed. */
@Component
@ConditionalOnProperty(name = "app.reconciliation.command")
class ReconciliationCommand implements ApplicationRunner {
    private final CaptureReconciliationBaselineApi baselines;
    private final RunReconciliationApi runs;
    private final ObjectMapper json;
    private final ConfigurableApplicationContext context;
    private final String command;
    private final UUID baselineId;
    private final boolean writersDrained;
    private final int batchSize;
    private final int maxFindings;

    ReconciliationCommand(CaptureReconciliationBaselineApi baselines, RunReconciliationApi runs,
            ObjectMapper json, ConfigurableApplicationContext context,
            @Value("${app.reconciliation.command}") String command,
            @Value("${app.reconciliation.baseline-id}") UUID baselineId,
            @Value("${app.reconciliation.writers-drained:false}") boolean writersDrained,
            @Value("${app.reconciliation.batch-size:500}") int batchSize,
            @Value("${app.reconciliation.max-findings:10000}") int maxFindings) {
        this.baselines = baselines; this.runs = runs; this.json = json; this.context = context;
        this.command = command; this.baselineId = baselineId; this.writersDrained = writersDrained;
        this.batchSize = batchSize; this.maxFindings = maxFindings;
    }

    @Override public void run(ApplicationArguments ignored) throws Exception {
        Object result = switch (command) {
            case "baseline" -> baselines.capture(new CaptureBaselineInput(baselineId, writersDrained, batchSize));
            case "run" -> runs.run(new ReconciliationInput(baselineId, batchSize, maxFindings));
            default -> throw new IllegalArgumentException("app.reconciliation.command must be baseline or run");
        };
        System.out.println(json.writeValueAsString(result));
        context.close();
        if (result instanceof ReconciliationReport report && report.status() == ReconciliationStatus.FAILED) {
            throw new IllegalStateException("Reconciliation command failed; inspect the persisted report and structured logs");
        }
    }
}
