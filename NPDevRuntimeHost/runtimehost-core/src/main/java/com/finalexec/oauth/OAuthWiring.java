package com.finalexec.oauth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.auth.JwtSigner;
import com.finalexec.auth.LoginController;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.AuthenticatedContextResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.DefaultResourceLoader;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.function.Supplier;

/**
 * SURF-8: binds the OAuth server's small interfaces to the app's real beans. Nothing here can stop an
 * app from booting: the signing key, the DataSource and the audit store are all resolved lazily, so an
 * app with OAuth off (or a partial configuration) simply answers 404 on every OAuth route.
 */
@Configuration
public class OAuthWiring {

    @Bean
    OAuthServerController.Settings oauthSettings(ModelHolder modelHolder) {
        return new ModelOAuthSettings(modelHolder);
    }

    /** JDBC store; an app with no DataSource gets a store that fails on use (OAuth is then off anyway). */
    @Bean
    OAuthStore oauthStore(ObjectProvider<DataSource> dataSource) {
        DataSource ds = dataSource.getIfAvailable();
        if (ds != null) {
            return new JdbcOAuthStore(ds);
        }
        return (OAuthStore) Proxy.newProxyInstance(OAuthStore.class.getClassLoader(), new Class<?>[]{OAuthStore.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        // The container hashes, compares and prints its beans while it wires them (spring-orm's
                        // PersistenceAnnotationBeanPostProcessor does a map lookup keyed by the bean), so these
                        // three must answer; only the store's own methods may fail. CI 2026-12-21.
                        return switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> "OAuthStore(no DataSource)";
                        };
                    }
                    throw new IllegalStateException("oauth needs a JDBC DataSource, but this app has none");
                });
    }

    @Bean(destroyMethod = "close")
    OAuthEphemeralStore oauthEphemeralStore() {
        return new OAuthEphemeralStore(Clock.systemUTC());
    }

    @Bean
    OAuthServerController.AccessTokenMinter oauthAccessTokenMinter(
            ObjectMapper objectMapper,
            ModelHolder modelHolder,
            ObjectProvider<DataSource> dataSource,
            @Value("${npdev.auth.jwt.private-key-path:}") String privateKeyPath,
            @Value("${npdev.auth.jwt.issuer:}") String issuer,
            @Value("${npdev.auth.jwt.audience:}") String audience) {
        return new OAuthAccessTokenMinter(objectMapper, lazyKey(privateKeyPath), issuer, audience,
                dataSource::getIfAvailable, () -> IdentityPackTableNames.tryResolve(modelHolder.get()));
    }

    @Bean
    OAuthServerController.Audit oauthAudit(ObjectProvider<AuditLogStore> auditLogStore) {
        return new AuditLogOAuthAudit(auditLogStore::getIfAvailable);
    }

    @Bean
    OAuthConsentApiController.CallerResolver oauthCallerResolver(ObjectProvider<AuthenticatedContextResolver> resolver,
                                                                 ModelHolder modelHolder) {
        return new AuthenticatedCallerResolver(resolver::getIfAvailable, modelHolder);
    }

    /** Parsed on first use and kept; null when no key path is configured. A bad key throws on first mint. */
    static Supplier<PrivateKey> lazyKey(String privateKeyPath) {
        return new Supplier<>() {
            private volatile PrivateKey key;

            @Override
            public PrivateKey get() {
                if (privateKeyPath == null || privateKeyPath.isBlank()) {
                    return null;
                }
                PrivateKey loaded = key;
                if (loaded == null) {
                    try {
                        loaded = JwtSigner.loadPrivateKey(
                                LoginController.readKeyFile(new DefaultResourceLoader(), privateKeyPath));
                    } catch (RuntimeException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new IllegalStateException("oauth: cannot read the JWT private key", e);
                    }
                    key = loaded;
                }
                return loaded;
            }
        };
    }
}
