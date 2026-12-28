package com.finalexec.auth;

import com.finalexec.config.DefaultTenant;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The first sign-in of a {@code jwt} app run on this machine: when nobody at all has an account, makes the
 * administrator {@value #USERNAME} with a random password and puts both in {@code secrets/}{@value #FILE_NAME}.
 * Without it a person had to take the Super User key to the Control Panel before they could sign in.
 *
 * <p>Only in the {@code dev} or {@code trial} profile (never together with {@code prod}), or when
 * {@code npdev.auth.first-admin.enabled=true}; {@code false} turns it off everywhere. A deployment keeps the Super User
 * key and the Control Panel. It also needs: sign-in on, {@code jwt}, a signing key (a verify-only app has no passwords),
 * the identity pack and a database that outlives the run.
 *
 * <p><b>One account, one file.</b> The account is saved only after the file is written, in one transaction, so a file
 * that cannot be written leaves no account. Two starts at once meet at the unique username: one of them saves nothing
 * and writes no file. The password is never logged, only where the file is.
 *
 * <p>Runs on {@link ApplicationReadyEvent}, after every start-up runner, so users a model's seeds create count too.
 */
@Component
public class FirstAdministratorBootstrapper {

    public static final String USERNAME = "admin";
    public static final String FILE_NAME = "FIRST_ADMIN.txt";

    private static final Logger LOG = Logger.getLogger(FirstAdministratorBootstrapper.class.getName());
    /** No look-alikes (0/O, 1/l/I): the password may be typed by hand. */
    private static final String PASSWORD_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int PASSWORD_LENGTH = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final ModelHolder modelHolder;
    private final Environment environment;
    private final boolean authEnabled;
    private final String authMode;
    private final String storageMode;
    private final boolean throwawayDatabase;
    private final String privateKeyPath;
    private final String enabled;
    private final String secretsDir;
    private final String homeTenant;
    private final String credentialTable;
    private final String credentialUserIdColumn;
    private final String credentialPasswordColumn;
    private final String superUserRole;

    public FirstAdministratorBootstrapper(
            ObjectProvider<DataSource> dataSourceProvider,
            ModelHolder modelHolder,
            Environment environment,
            @Value("${npdev.auth.enabled:true}") boolean authEnabled,
            @Value("${npdev.auth.mode:apikey}") String authMode,
            @Value("${npdev.storage.mode:in-memory}") String storageMode,
            @Value("${npdev.trial.database-override:false}") boolean throwawayDatabase,
            @Value("${npdev.auth.jwt.private-key-path:}") String privateKeyPath,
            @Value("${npdev.auth.first-admin.enabled:}") String enabled,
            @Value("${npdev.superuser.key-file-dir:secrets}") String secretsDir,
            @Value("${npdev.tenant.default-id:dev}") String homeTenant,
            @Value("${npdev.auth.login.credential-table:usuarios}") String credentialTable,
            @Value("${npdev.auth.login.credential-user-id-column:user_id}") String credentialUserIdColumn,
            @Value("${npdev.auth.login.credential-password-column:senha_hash}") String credentialPasswordColumn,
            @Value("${npdev.security.super-user-role:ADMIN}") String superUserRole
    ) {
        this.dataSourceProvider = dataSourceProvider;
        this.modelHolder = modelHolder;
        this.environment = environment;
        this.authEnabled = authEnabled;
        this.authMode = authMode;
        this.storageMode = storageMode;
        this.throwawayDatabase = throwawayDatabase;
        this.privateKeyPath = privateKeyPath;
        this.enabled = enabled;
        this.secretsDir = secretsDir;
        this.homeTenant = homeTenant;
        this.credentialTable = credentialTable;
        this.credentialUserIdColumn = credentialUserIdColumn;
        this.credentialPasswordColumn = credentialPasswordColumn;
        this.superUserRole = superUserRole;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void createWhenNobodyCanSignIn() {
        if (!wanted()) {
            return;
        }
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            return;
        }
        Optional<IdentityPackTableNames> tables = IdentityPackTableNames.tryResolve(modelHolder.get());
        if (tables.isEmpty()) {
            return;
        }
        Path file = Path.of(secretsDir).resolve(FILE_NAME).toAbsolutePath();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            if (create(connection, tables.get(), file)) {
                announce(file);
            }
        } catch (Exception failure) {
            LOG.log(Level.WARNING, "No first administrator was made and nothing was saved. Fix the cause and start "
                    + "again, or add a login in the Control Panel with the Super User key. Target file: " + file, failure);
        }
    }

    private boolean wanted() {
        return authEnabled
                && "jwt".equalsIgnoreCase(authMode.trim())
                && !privateKeyPath.isBlank()
                && !"in-memory".equalsIgnoreCase(storageMode.trim())
                && !throwawayDatabase
                && switchedOn();
    }

    private boolean switchedOn() {
        if (!enabled.isBlank()) {
            return Boolean.parseBoolean(enabled.trim());
        }
        List<String> profiles = Arrays.asList(environment.getActiveProfiles());
        return (profiles.contains("dev") || profiles.contains("trial")) && !profiles.contains("prod");
    }

    /** @return {@code true} when the account now exists and the file holds its password */
    private boolean create(Connection connection, IdentityPackTableNames tables, Path file) throws Exception {
        boolean written = false;
        boolean committed = false;
        try {
            if (IdentityProvisioning.anyUser(connection, tables)) {
                return false;
            }
            String password = newPassword();
            IdentityProvisioning.createAdministrator(connection, tables, credentialTable, credentialUserIdColumn,
                    credentialPasswordColumn, USERNAME, "Admin", null, password,
                    DefaultTenant.orDefault(homeTenant), "Made on the first start", superUserRole);
            SecretFiles.write(file, fileContent(password));
            written = true;
            connection.commit();
            committed = true;
            return true;
        } finally {
            if (!committed) {
                discard(connection, written ? file : null);
            }
        }
    }

    /** Undoes the account, and the file when it was already written for it. */
    private static void discard(Connection connection, Path writtenFile) throws SQLException, IOException {
        try {
            connection.rollback();
        } finally {
            if (writtenFile != null) {
                Files.deleteIfExists(writtenFile);
            }
        }
    }

    static String newPassword() {
        int length = Math.min(PasswordPolicy.MAX_LENGTH, Math.max(PASSWORD_LENGTH, PasswordPolicy.minLength()));
        String password;
        do {
            StringBuilder candidate = new StringBuilder(length);
            for (int i = 0; i < length; i++) {
                candidate.append(PASSWORD_ALPHABET.charAt(RANDOM.nextInt(PASSWORD_ALPHABET.length())));
            }
            password = candidate.toString();
        } while (PasswordPolicy.violation(password, USERNAME) != null);
        return password;
    }

    /** UTF-8, two data lines; every other line starts with {@code #}. Read by clients, so keep the two names. */
    private static String fileContent(String password) {
        return "# The first administrator of this app, made on its first start.\n"
                + "# Sign in with these two values and change the password. This file does not follow the change.\n"
                + "username=" + USERNAME + "\n"
                + "password=" + password + "\n";
    }

    private static void announce(Path file) {
        String bar = "=".repeat(74);
        System.out.println(bar);
        System.out.println("First administrator created. The username and password to sign in with are in:");
        System.out.println("  " + file);
        System.out.println(bar);
    }
}
