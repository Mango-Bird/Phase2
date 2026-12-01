package sa.uet.digitalwallet_system.platform.observability;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SafeExceptionDiagnosticTest {
    @Test void excludesMessagesSuppressedDataAndFileNamesButRetainsCauseTypesAndFrames() {
        var inner=new IllegalArgumentException("PRIVATE_PASSWORD");
        var outer=new IllegalStateException("PRIVATE_SQL",inner);
        outer.addSuppressed(new RuntimeException("PRIVATE_TOKEN"));
        outer.setStackTrace(new StackTraceElement[]{new StackTraceElement("SafeService","execute","PRIVATE_FILE",42)});
        var diagnostic=SafeExceptionDiagnostic.render(outer);
        assertThat(diagnostic).contains("IllegalStateException","IllegalArgumentException","SafeService.execute:42")
                .doesNotContain("PRIVATE_PASSWORD","PRIVATE_SQL","PRIVATE_TOKEN","PRIVATE_FILE");
    }
    @Test void cyclesAndDeepStacksAreBounded() {
        var cyclic=new RuntimeException("PRIVATE") { @Override public synchronized Throwable getCause() { return this; } };
        assertThat(SafeExceptionDiagnostic.render(cyclic)).doesNotContain("PRIVATE").hasSizeLessThan(16_385);
        var large=new RuntimeException("PRIVATE");
        var frames=new StackTraceElement[1000];
        java.util.Arrays.fill(frames,new StackTraceElement("Service".repeat(200),"execute",null,10));large.setStackTrace(frames);
        assertThat(SafeExceptionDiagnostic.render(large)).hasSizeLessThan(16_385).doesNotContain("PRIVATE");
    }
    @Test void sqlDiagnosticsRetainOnlyWhitelistedStateAndVendorCode() {
        assertThat(SafeExceptionDiagnostic.render(new java.sql.SQLException("PRIVATE_SQL_PASSWORD","22001",1406)))
                .contains("state=22001","vendor=1406").doesNotContain("PRIVATE_SQL_PASSWORD");
        assertThat(SafeExceptionDiagnostic.render(new java.sql.SQLException("PRIVATE","PRIVATE_STATE",99)))
                .contains("vendor=99").doesNotContain("PRIVATE","state=");
    }
}
