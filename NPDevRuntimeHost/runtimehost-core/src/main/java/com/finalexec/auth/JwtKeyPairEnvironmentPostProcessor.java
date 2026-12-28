package com.finalexec.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * What a {@code jwt} app needs before it can boot with no setting but {@code auth.mode=jwt}: its local defaults, then
 * the signing pair.
 *
 * <p><b>Local defaults.</b> Issuer, audience and the two key paths under the app's own {@code secrets/jwt/}. They go in
 * as the LOWEST property source, so an environment variable, a profile YAML (or any other configuration file), the
 * command line and the Docker files all win. A path set blank on purpose (verify-only, REG-9) stays blank, and so does
 * the private key path of a deployment that names only a public key. The {@code prod} profile gets no default: it stays
 * fail-closed, as with API keys ({@link ApiKeyFirstBootEnvironmentPostProcessor}).
 *
 * <p><b>REG-228.</b> A missing pair used to crash the boot inside {@code LoginController} with a raw
 * {@code NoSuchFileException}, before {@code StartupValidator} could report anything. When both files are missing a
 * pair is made. {@code secrets/} is one of the directories a regeneration keeps, so the default pair survives rebuilds.
 *
 * <p>Registered in {@code META-INF/spring.factories}: this runs once the {@code Environment} is fully resolved
 * (profile-specific YAML like {@code application-wmsoffice.yml} already merged in) but strictly BEFORE any bean, the
 * one seam early enough to provision the files before anything reads them. It deliberately does not implement
 * {@link org.springframework.core.Ordered}: the default (lowest) precedence runs after
 * {@code ConfigDataEnvironmentPostProcessor}, so profile overrides are already resolved here.
 */
public class JwtKeyPairEnvironmentPostProcessor implements EnvironmentPostProcessor {

    static final String PROPERTY_SOURCE_NAME = "npdevLocalJwtDefaults";

    /** The same two values the Docker files use (generator {@code AppAuthMode}). */
    static final String DEFAULT_ISSUER = "npdev-app";
    static final String DEFAULT_AUDIENCE = "npdev-runtime";
    static final String DEFAULT_PUBLIC_KEY_PATH = "secrets/jwt/jwt-public.pem";
    static final String DEFAULT_PRIVATE_KEY_PATH = "secrets/jwt/jwt-private-pkcs8.pem";

    private static final String ISSUER = "npdev.auth.jwt.issuer";
    private static final String AUDIENCE = "npdev.auth.jwt.audience";
    private static final String PUBLIC_KEY_PATH = "npdev.auth.jwt.public-key-path";
    private static final String PRIVATE_KEY_PATH = "npdev.auth.jwt.private-key-path";

    private static final Logger LOG = Logger.getLogger(JwtKeyPairEnvironmentPostProcessor.class.getName());
    private static final int RSA_KEY_SIZE_BITS = 2048;
    private static final int PEM_LINE_LENGTH = 64;

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String mode = environment.getProperty("npdev.auth.mode", "");
        if (!"jwt".equalsIgnoreCase(mode)) {
            return;
        }
        if (!Arrays.asList(environment.getActiveProfiles()).contains("prod")) {
            addLocalDefaults(environment);
        }
        provisionKeyPair(environment);
    }

    static void addLocalDefaults(ConfigurableEnvironment environment) {
        boolean publicPathSet = environment.containsProperty(PUBLIC_KEY_PATH);
        boolean privatePathSet = environment.containsProperty(PRIVATE_KEY_PATH);
        Map<String, Object> defaults = new LinkedHashMap<>();
        if (!publicPathSet) {
            defaults.put(PUBLIC_KEY_PATH, DEFAULT_PUBLIC_KEY_PATH);
        }
        // A deployment that names a public key and no private one only verifies somebody else's tokens (REG-9):
        // a default private path there would point at a file that does not exist and stop the boot.
        if (!privatePathSet && !publicPathSet) {
            defaults.put(PRIVATE_KEY_PATH, DEFAULT_PRIVATE_KEY_PATH);
        }
        boolean signsItsOwnTokens = privatePathSet
                ? !environment.getProperty(PRIVATE_KEY_PATH, "").isBlank()
                : !publicPathSet;
        // Who the tokens are from and for is only guessed for tokens this app mints itself; a verify-only deployment
        // has to say it, and keeps the start-up error when it does not.
        if (signsItsOwnTokens) {
            if (!environment.containsProperty(ISSUER)) {
                defaults.put(ISSUER, DEFAULT_ISSUER);
            }
            if (!environment.containsProperty(AUDIENCE)) {
                defaults.put(AUDIENCE, DEFAULT_AUDIENCE);
            }
        }
        if (!defaults.isEmpty()) {
            environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, defaults));
        }
    }

    private static void provisionKeyPair(ConfigurableEnvironment environment) {
        String publicKeyPath = environment.getProperty(PUBLIC_KEY_PATH, "").trim();
        String privateKeyPath = environment.getProperty(PRIVATE_KEY_PATH, "").trim();
        // A blank path is a legitimate verify-only deployment (REG-9): nothing to provision.
        // classpath: paths name a key shipped inside the jar -- never auto-generated or overwritten.
        if (publicKeyPath.isBlank() || privateKeyPath.isBlank()
                || publicKeyPath.startsWith("classpath:") || privateKeyPath.startsWith("classpath:")) {
            return;
        }
        Path publicPath = Path.of(publicKeyPath);
        Path privatePath = Path.of(privateKeyPath);
        // Only provision when BOTH are missing. One present and the other missing is a real
        // misconfiguration (a half-deleted or hand-edited pair) -- surfacing that as a clear
        // StartupValidator error is more honest than silently minting a mismatched replacement half.
        if (Files.exists(publicPath) || Files.exists(privatePath)) {
            return;
        }
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(RSA_KEY_SIZE_BITS);
            KeyPair keyPair = generator.generateKeyPair();
            writePem(privatePath, "PRIVATE KEY", keyPair.getPrivate().getEncoded());
            writePem(publicPath, "PUBLIC KEY", keyPair.getPublic().getEncoded());
            LOG.warning(() -> "REG-228: no JWT signing key pair at '" + privateKeyPath + "' / '"
                    + publicKeyPath + "' -- made a new RSA-" + RSA_KEY_SIZE_BITS
                    + " pair. Tokens signed with an earlier pair are no longer accepted.");
        } catch (Exception generationFailure) {
            // Don't block boot differently than before this fix: leave both files absent so
            // StartupValidator's own check reports its existing clear "does not point at a readable
            // key file" message instead of this class failing boot with a less legible cause.
            LOG.log(Level.WARNING, "REG-228: failed to auto-provision a JWT signing keypair at '"
                    + privateKeyPath + "' / '" + publicKeyPath + "'", generationFailure);
        }
    }

    private static void writePem(Path path, String label, byte[] derBytes) throws IOException {
        String base64 = Base64.getMimeEncoder(PEM_LINE_LENGTH, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(derBytes);
        SecretFiles.write(path, "-----BEGIN " + label + "-----\n" + base64 + "\n-----END " + label + "-----\n");
    }
}
