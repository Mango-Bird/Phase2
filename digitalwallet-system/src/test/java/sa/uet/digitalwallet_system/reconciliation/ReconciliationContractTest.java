package sa.uet.digitalwallet_system.reconciliation;

import static org.assertj.core.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import sa.uet.digitalwallet_system.reconciliation.api.ReconciliationInput;

class ReconciliationContractTest {
    @Test void defaultsAreBounded() {
        var input = ReconciliationInput.defaults(UUID.randomUUID());
        assertThat(input.batchSize()).isEqualTo(500);
        assertThat(input.maxFindings()).isEqualTo(10_000);
    }

    @Test void rejectsUnboundedOrMissingInputs() {
        assertThatThrownBy(() -> new ReconciliationInput(null, 500, 10_000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReconciliationInput(UUID.randomUUID(), 1_001, 10_000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReconciliationInput(UUID.randomUUID(), 500, 100_001)).isInstanceOf(IllegalArgumentException.class);
    }
}
