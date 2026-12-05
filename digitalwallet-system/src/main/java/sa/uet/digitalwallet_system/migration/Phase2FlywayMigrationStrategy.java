package sa.uet.digitalwallet_system.migration;

import java.util.Arrays;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.ValidateResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.stereotype.Component;

/**
 * Keeps normal Flyway ordering strict while supporting the one repository-created history where
 * main applied V6 before C07-B's reserved V4 was merged.
 */
@Component
public final class Phase2FlywayMigrationStrategy implements FlywayMigrationStrategy {

    private static final Logger LOGGER = LoggerFactory.getLogger(Phase2FlywayMigrationStrategy.class);
    private static final String NOTIFICATION_VERSION = "4";
    private static final String RECONCILIATION_VERSION = "6";

    @Override
    public void migrate(Flyway flyway) {
        if (flyway.getConfiguration().isOutOfOrder()) {
            throw new FlywayException("C07-B requires flyway outOfOrder=false");
        }

        MigrationInfo[] migrations = flyway.info().all();
        if (Arrays.stream(migrations).anyMatch(info -> info.getState() == MigrationState.OUT_OF_ORDER)) {
            throw new FlywayException("C07-B refuses a history containing out-of-order migrations");
        }
        boolean reconciliationApplied = isSuccessfullyApplied(migrations, RECONCILIATION_VERSION);
        boolean notificationApplied = isSuccessfullyApplied(migrations, NOTIFICATION_VERSION);

        if (!reconciliationApplied || notificationApplied) {
            flyway.migrate();
            return;
        }

        List<String> ignoredVersions = Arrays.stream(migrations)
                .filter(info -> info.getState() == MigrationState.IGNORED)
                .map(info -> info.getVersion() == null ? "<repeatable>" : info.getVersion().getVersion())
                .toList();
        if (!ignoredVersions.equals(List.of(NOTIFICATION_VERSION))) {
            throw new FlywayException("Refusing guarded C07-B roll-forward: expected only V4 to be ignored "
                    + "after applied V6, but ignored migrations were " + ignoredVersions);
        }

        LOGGER.warn("Detected applied V6 with missing V4; applying the V7 C07-B roll-forward "
                + "with outOfOrder disabled and an exact ignored-V4 validation exception");
        Flyway compatibilityFlyway = Flyway.configure()
                .configuration(flyway.getConfiguration())
                .outOfOrder(false)
                .ignoreMigrationPatterns("*:future", "*:ignored")
                .load();
        compatibilityFlyway.migrate();

        ValidateResult validation = compatibilityFlyway.validateWithResult();
        if (!validation.validationSuccessful) {
            throw new FlywayException("C07-B roll-forward validation failed: "
                    + validation.getAllErrorMessages());
        }
    }

    private static boolean isSuccessfullyApplied(MigrationInfo[] migrations, String version) {
        return Arrays.stream(migrations)
                .filter(info -> info.getVersion() != null)
                .filter(info -> version.equals(info.getVersion().getVersion()))
                .map(MigrationInfo::getState)
                .anyMatch(state -> state == MigrationState.SUCCESS);
    }
}
