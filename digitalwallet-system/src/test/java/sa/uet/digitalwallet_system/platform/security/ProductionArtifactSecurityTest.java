package sa.uet.digitalwallet_system.platform.security;

import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.Properties;
import java.util.jar.JarFile;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

/** Gradle test depends on bootJar and declares it as an input, so this never audits a stale artifact. */
class ProductionArtifactSecurityTest {
    @Test void productionJarContainsOnlyExternalJwtReferencesAndNoKnownNonProductionKeysOrTestClasses() throws Exception {
        String path=System.getProperty("c09.application.jar");assertThat(path).as("Run via Gradle's artifact-aware test task").isNotBlank();
        try(var jar=new JarFile(Path.of(path).toFile())) {
            for(String resource:new String[]{"application.properties","application-dev.properties"}) {
                var properties=new Properties();var entry=jar.getJarEntry("BOOT-INF/classes/"+resource);assertThat(entry).isNotNull();
                try(var input=jar.getInputStream(entry)) { properties.load(input); }
                // Report only a boolean and filename on failure, never dump a potentially leaked key.
                assertThat("${APP_JWT_SECRET}".equals(properties.getProperty("app.jwt.secret"))).as("External-only signing config: %s",resource).isTrue();
            }
            int audited=0;var entries=jar.entries();
            while(entries.hasMoreElements()) {
                var entry=entries.nextElement();if(entry.isDirectory()||!entry.getName().startsWith("BOOT-INF/classes/")) continue;
                audited++;String content;
                try(var input=jar.getInputStream(entry)) { content=new String(input.readAllBytes(),StandardCharsets.ISO_8859_1); }
                for(String marker:new String[]{"dev-only-signing-key-never-use-in-production-2026",
                        "test-only-signing-key-never-use-in-production-2026","c04-two-instance-test-only-signing-secret-0123456789",
                        "separate-dev-test-only-secret-0123456789abcdef","PRIVATE_C09_PASSWORD_BANK_ACCOUNT"}) {
                    assertThat(content.contains(marker)).as("Known non-production signing material in %s",entry.getName()).isFalse();
                }
                assertThat(entry.getName().endsWith("Test.class")||entry.getName().contains("PaymentDatabaseHttpTestSupport"))
                        .as("Test class packaged in %s",entry.getName()).isFalse();
            }
            assertThat(audited).isGreaterThan(0);
        }
    }
}
