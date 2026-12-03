package sa.uet.digitalwallet_system.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers
class ReconciliationCommandSmokeIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("c10_command").withUsername("test_user").withPassword("test_password");
    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    static JdbcTemplate jdbc;

    @BeforeAll static void schema() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").baselineOnMigrate(false).outOfOrder(false).load().migrate();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test void productionNonWebCommandsAndOnboardingAreTimezoneIndependent() throws Exception {
        for (String zone : List.of("UTC", "Asia/Ho_Chi_Minh")) {
            clearBusinessData();
            String suffix = zone.equals("UTC") ? "utc" : "utc7";

            Ids legacy = onboard(zone, suffix + "_legacy");
            jdbc.update("UPDATE wallets SET balance=700 WHERE id=?", legacy.wallet());
            UUID baseline = UUID.randomUUID();

            ProcessResult baselineResult = command(zone, "baseline",
                    "--app.reconciliation.baseline-id=" + baseline,
                    "--app.reconciliation.writers-drained=true",
                    "--app.reconciliation.batch-size=500");
            JsonNode baselineJson = validJson(baselineResult);
            assertThat(baselineResult.exitCode()).isZero();
            assertThat(baselineResult.output()).doesNotContain("Tomcat started", "Netty started");
            assertThat(baselineJson.get("baselineId").asText()).isEqualTo(baseline.toString());
            assertThat(baselineJson.get("walletCount").asLong()).isEqualTo(1);
            assertThat(baselineJson.get("capturedAt").isTextual()).isTrue();

            Ids postWithoutHistory = onboard(zone, suffix + "_zero");
            Ids postWithHistory = onboard(zone, suffix + "_money");
            if (zone.equals("Asia/Ho_Chi_Minh")) {
                java.time.Instant oldJdbcClassificationValue = jdbc.queryForObject(
                        "SELECT created_at FROM wallets WHERE id=?",
                        (rs, row) -> rs.getTimestamp(1).toInstant(), postWithoutHistory.wallet());
                assertThat(oldJdbcClassificationValue)
                        .as("the old JDBC timestamp comparison reproduces the UTC+7 misclassification")
                        .isBefore(java.time.Instant.parse(baselineJson.get("capturedAt").asText()));
            }
            long bankId = 9_000 + postWithHistory.wallet();
            jdbc.update("""
                    INSERT INTO linked_bank_accounts(id,wallet_id,bank_code,bank_name,account_number_masked,holder_name,status,linked_at)
                    VALUES (?,?,'C10','C10 Bank','******0010','C10','ACTIVE',UTC_TIMESTAMP(6))
                    """, bankId, postWithHistory.wallet());
            topup(zone, postWithHistory.user(), bankId);

            ProcessResult runResult = command(zone, "run",
                    "--app.reconciliation.baseline-id=" + baseline,
                    "--app.reconciliation.batch-size=500",
                    "--app.reconciliation.max-findings=10000");
            JsonNode runJson = validJson(runResult);
            assertThat(runResult.exitCode()).isZero();
            assertThat(runJson.get("status").asText()).isEqualTo("COMPLETED");
            assertThat(runJson.get("matchedCount").asLong()).isEqualTo(3);
            assertThat(runJson.get("findingCount").asLong()).isZero();
            assertThat(runJson.get("startedAt").isTextual()).isTrue();
            assertThat(runJson.get("findings").isArray()).isTrue();
            assertThat(balance(postWithoutHistory.wallet())).isZero();
            assertThat(balance(postWithHistory.wallet())).isEqualTo(25);
            assertThat(count("reconciliation_baseline_wallets", baseline, legacy.wallet())).isOne();
            assertThat(count("reconciliation_baseline_wallets", baseline, postWithoutHistory.wallet())).isZero();
            assertThat(count("reconciliation_baseline_wallets", baseline, postWithHistory.wallet())).isZero();
            assertThat(count("reconciliation_openings", baseline, legacy.wallet())).isOne();

            jdbc.update("DELETE FROM reconciliation_openings WHERE baseline_id=? AND wallet_id=?",
                    baseline.toString(), legacy.wallet());
            JsonNode damaged = validJson(command(zone, "run",
                    "--app.reconciliation.baseline-id=" + baseline,
                    "--app.reconciliation.batch-size=500",
                    "--app.reconciliation.max-findings=10000"));
            assertThat(damaged.get("insufficientCount").asLong()).isOne();
            JsonNode finding = damaged.get("findings").get(0);
            assertThat(finding.get("walletId").asLong()).isEqualTo(legacy.wallet());
            assertThat(finding.get("type").asText()).isEqualTo("INSUFFICIENT_DATA");
            assertThat(finding.get("openingBalance").isNull()).isTrue();
            assertThat(finding.get("actualBalance").bigIntegerValue()).isEqualTo(java.math.BigInteger.valueOf(700));
        }
    }

    @Test void failedRunPrintsContractJsonAndReturnsNonZeroExitCode() throws Exception {
        clearBusinessData();
        ProcessResult failed = command("Asia/Ho_Chi_Minh", "run",
                "--app.reconciliation.baseline-id=" + UUID.randomUUID(),
                "--app.reconciliation.batch-size=500",
                "--app.reconciliation.max-findings=10000");
        assertThat(failed.exitCode()).isNotZero();
        assertThat(validJson(failed).get("status").asText()).isEqualTo("FAILED");
    }

    private static Ids onboard(String zone, String suffix) throws Exception {
        Path result = Files.createTempFile("c10-onboard-", ".txt");
        ProcessResult process = scenario(zone, result, "onboard", suffix);
        assertThat(process.exitCode()).withFailMessage(process.output()).isZero();
        String[] ids = Files.readString(result).split(",");
        Files.deleteIfExists(result);
        return new Ids(Long.parseLong(ids[0]), Long.parseLong(ids[1]));
    }

    private static void topup(String zone, long actor, long bank) throws Exception {
        Path result = Files.createTempFile("c10-topup-", ".txt");
        ProcessResult process = scenario(zone, result, "topup", Long.toString(actor), Long.toString(bank));
        assertThat(process.exitCode()).withFailMessage(process.output()).isZero();
        assertThat(Files.readString(result)).isNotBlank();
        Files.deleteIfExists(result);
    }

    private static ProcessResult scenario(String zone, Path result, String... action) throws Exception {
        var arguments = new ArrayList<String>();
        arguments.add(javaExecutable()); arguments.add("-Duser.timezone=" + zone);
        arguments.add("-cp"); arguments.add(System.getProperty("c10.test.classes") + java.io.File.pathSeparator
                + System.getProperty("c04.production.classpath"));
        arguments.add("sa.uet.digitalwallet_system.reconciliation.support.ReconciliationScenarioProcess");
        arguments.add(result.toString()); arguments.addAll(List.of(action)); arguments.addAll(commonProperties());
        return execute(arguments);
    }

    private static ProcessResult command(String zone, String command, String... commandProperties) throws Exception {
        var arguments = new ArrayList<String>();
        arguments.add(javaExecutable()); arguments.add("-Duser.timezone=" + zone);
        arguments.add("-cp"); arguments.add(System.getProperty("c04.production.classpath"));
        arguments.add("sa.uet.digitalwallet_system.DigitalwalletSystemApplication");
        arguments.addAll(commonProperties());
        arguments.add("--app.reconciliation.command=" + command);
        arguments.addAll(List.of(commandProperties));
        return execute(arguments);
    }

    private static List<String> commonProperties() {
        return List.of("--spring.main.web-application-type=none", "--spring.main.banner-mode=off",
                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                "--spring.datasource.username=" + MYSQL.getUsername(),
                "--spring.datasource.password=" + MYSQL.getPassword(),
                "--app.jwt.secret=c10-command-test-only-signing-secret-0123456789",
                "--management.server.port=0", "--logging.level.root=WARN");
    }

    private static ProcessResult execute(List<String> arguments) throws Exception {
        Path log = Files.createTempFile("c10-process-", ".log");
        Process process = new ProcessBuilder(arguments).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        boolean completed = process.waitFor(Duration.ofSeconds(90).toMillis(), TimeUnit.MILLISECONDS);
        if (!completed) process.destroyForcibly();
        assertThat(completed).withFailMessage("Forked process timed out: %s", String.join(" ", arguments)).isTrue();
        String output = Files.readString(log);
        Files.deleteIfExists(log);
        return new ProcessResult(process.exitValue(), output);
    }

    private static JsonNode validJson(ProcessResult result) throws Exception {
        String line = result.output().lines().filter(value -> value.startsWith("{")).reduce((a, b) -> b).orElseThrow();
        return JSON.readTree(line);
    }

    private static String javaExecutable() {
        String name = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", name).toString();
    }

    private static long balance(long wallet) {
        return jdbc.queryForObject("SELECT balance FROM wallets WHERE id=?", Long.class, wallet);
    }

    private static long count(String table, UUID baseline, long wallet) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE baseline_id=? AND wallet_id=?",
                Long.class, baseline.toString(), wallet);
    }

    private static void clearBusinessData() {
        for (String table : List.of("reconciliation_findings", "reconciliation_runs", "reconciliation_openings",
                "reconciliation_baseline_wallets", "reconciliation_baselines", "outbox_events",
                "idempotency_requests", "transactions", "linked_bank_accounts", "wallets", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    record Ids(long user, long wallet) {}
    record ProcessResult(int exitCode, String output) {}
}
