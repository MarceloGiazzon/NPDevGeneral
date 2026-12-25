package com.finalexec.controlpanel;

import com.finalexec.npdev.service.CredentialRegistryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Super User key file lives in {@code secrets/}, which regeneration keeps. The database holds only a hash, so a
 * lost file is never written again by itself: the start-up says how to replace the key.
 */
class SuperUserKeyFileTest {

    @Test
    void theKeyFileDefaultsToTheDirectoryARebuildKeeps() {
        Value keyFileDir = SuperUserBootstrapper.class.getConstructors()[0].getParameters()[2]
                .getAnnotation(Value.class);

        assertEquals("${npdev.superuser.key-file-dir:secrets}", keyFileDir.value());
    }

    @Test
    void aLostKeyFileIsNotReIssuedButTheStartUpSaysHowToReplaceTheKey() throws Exception {
        CredentialRegistryService registry = new CredentialRegistryService(new Fixed(database()));
        Path dir = Files.createTempDirectory("superuser-key-").resolve("secrets");
        SuperUserBootstrapper bootstrapper = new SuperUserBootstrapper(registry, false, dir.toString(), "", "");

        String firstStart = output(bootstrapper);
        Path keyFile = dir.resolve("SUPER_USER_KEY.txt");
        assertTrue(Files.exists(keyFile), "issued into secrets/, creating it");
        assertFalse(output(bootstrapper).contains("FORCEREISSUE"), "nothing to say while the file is there");

        Files.delete(keyFile);
        String afterTheFileWasLost = output(bootstrapper);

        assertTrue(firstStart.contains("SUPER USER KEY"));
        assertTrue(afterTheFileWasLost.contains("NPDEV_SUPERUSER_FORCEREISSUE=true"), afterTheFileWasLost);
        assertFalse(Files.exists(keyFile), "never replaced without being asked: the person may hold the old key");
        assertEquals(1, registry.list().size());
    }

    private static String output(SuperUserBootstrapper bootstrapper) {
        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            bootstrapper.run(new DefaultApplicationArguments());
        } finally {
            System.setOut(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private static DataSource database() throws Exception {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:superuser-key-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE npdev_api_credential (credential_id VARCHAR(64) PRIMARY KEY, "
                    + "key_hash VARCHAR(64), tenant_id VARCHAR(120), actor_id VARCHAR(120), "
                    + "roles VARCHAR(255), status VARCHAR(32), created_at_ms BIGINT)");
            statement.execute("CREATE TABLE npdev_api_credential_policy (credential_id VARCHAR(64) PRIMARY KEY, "
                    + "label VARCHAR(255), expires_at_ms BIGINT, last_used_at_ms BIGINT, created_by VARCHAR(255))");
        }
        return dataSource;
    }

    private record Fixed(DataSource dataSource) implements ObjectProvider<DataSource> {
        @Override
        public DataSource getObject(Object... args) {
            return dataSource;
        }

        @Override
        public DataSource getObject() {
            return dataSource;
        }

        @Override
        public DataSource getIfAvailable() {
            return dataSource;
        }

        @Override
        public DataSource getIfAvailable(Supplier<DataSource> defaultSupplier) {
            return dataSource;
        }

        @Override
        public DataSource getIfUnique() {
            return dataSource;
        }

        @Override
        public DataSource getIfUnique(Supplier<DataSource> defaultSupplier) {
            return dataSource;
        }
    }
}
