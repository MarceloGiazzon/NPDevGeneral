package com.finalexec.config;

import com.finalexec.db.LiveConceptUiManifestSupport;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.ResourceTransformerChain;
import org.springframework.web.servlet.resource.TransformedResource;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * REG-109 fix (Fast Lane plan item 1b): the generated static UI bundle
 * ({@code static/shell.js}, {@code static/npdev-business-ui/{index.html,app.js,style.css,
 * generated-ui-manifest.json}}) had no external-path override, unlike {@code NPDevModelProvider}'s
 * {@code compiled-model.json} (LC-C2) or {@code RuntimeMetadataService}'s catalogs (REG-103) --
 * confirmed by REG-109's own filing: no {@code WebMvcConfigurer.addResourceLocations} override
 * existed anywhere in this module, so the bundle was reachable only from the packaged jar's
 * classpath.
 *
 * <p>Mirrors the SAME "external directory wins, classpath is the fallback" precedent those two
 * already established, applied to Spring's static-resource pipeline instead of a
 * {@code ClassPathResource} load: an external {@code file:} location is registered BEFORE the
 * default classpath locations Spring Boot's own autoconfiguration would otherwise register (this
 * class registering a handler for {@code /**} makes {@code WebMvcAutoConfiguration} back off, per
 * {@code ResourceHandlerRegistry#hasMappingForPattern}) -- so overwriting a file under the external
 * directory and either reloading the resource cache or restarting the JVM is enough to serve new
 * content, no rebuild required, same shape as the compiled-model/compiled-metadata fast path.
 *
 * <p>Confirmed (not assumed) before writing this: {@code business-ui-index.mustache}/
 * {@code business-ui-app.mustache} reference these assets by plain relative URL
 * ({@code /shell.js}, {@code ./app.js}, {@code ./generated-ui-manifest.json}) -- no content hash, no
 * cache-busting query string -- so an override-directory fix does not need to rewrite any HTML/JS
 * reference, only the resource-location resolution order. {@code npdev.static-ui.path} defaults to
 * the SAME {@code npdev-generated/src/main/resources/static} relative layout the generator already
 * writes to (mirroring {@code RuntimeMetadataService}'s {@code npdev.generated-resources.path}
 * default), so an unconfigured app's behaviour is unchanged in effect: the external directory
 * already holds a byte-identical copy of what is baked into the jar until something writes fresh
 * content there.
 *
 * <p><b>Cache policy</b> (the handler replaced Spring Boot's, so {@code spring.web.resources.cache.*} does not apply
 * here). Because nothing is content-versioned, a long-lived {@code immutable} lifetime would pin a person to old code
 * after a redeploy; so every asset gets a SHORT one ({@code npdev.static-ui.cache-seconds}, default 300) and the files
 * that decide WHAT loads -- HTML pages, JSON manifests and the service worker -- are always revalidated
 * ({@code no-cache}: a conditional request answered {@code 304} costs a round trip, not the bytes). A stale
 * {@code npdev-sw.js} is how a PWA gets stuck on an old shell, so that one is never reused without asking. The policy
 * is set per registration rather than in an interceptor because Spring applies a registration's {@code CacheControl}
 * only to a resource it FOUND: an interceptor would also stamp {@code max-age} on the 404 of an unmapped {@code /api/..}
 * request, and a browser would then keep serving that 404. {@code cache-seconds=0} (the {@code dev} profile, where the
 * Manager's hot-swap and Studio preview rewrite files under the app) makes everything {@code no-cache}.
 *
 * <p>The one exception to "serve the file": {@code generated-ui-manifest.json} is served with what live model reloads
 * added ({@link LiveConceptUiManifestSupport}), which is never written into the signed file.
 */
@Configuration
public class StaticUiResourceConfig implements WebMvcConfigurer {

    private static final String STATIC_UI_PATH_DEFAULT = "npdev-generated/src/main/resources/static";

    // The same classpath locations Spring Boot's own WebMvcAutoConfiguration registers for "/**" by
    // default (WebProperties.Resources.CLASSPATH_RESOURCE_LOCATIONS) -- kept identical so replacing
    // the "/**" handler here does not silently drop coverage for any of them.
    private static final List<String> DEFAULT_CLASSPATH_LOCATIONS = List.of(
            "classpath:/META-INF/resources/",
            "classpath:/resources/",
            "classpath:/static/",
            "classpath:/public/"
    );

    /** Searched last: stand-ins for optional files the pages always ask for (today only {@code theme.css}). */
    private static final String FALLBACK_LOCATION = "classpath:/npdev-fallback/";

    /** How long a browser may reuse a static asset without asking again; 0 = always revalidate. */
    static final int CACHE_SECONDS_DEFAULT = 300;

    /** Deepest directory level the always-revalidate patterns cover ({@code /a/b/c/d/e/x.html}); deeper files get the short lifetime. */
    static final int REVALIDATE_MAX_DEPTH = 5;

    /** The service worker: never from the HTTP cache. */
    static final String SERVICE_WORKER_PATH = "/npdev-sw.js";

    private final String staticUiPath;
    private final int cacheSeconds;
    private final LiveConceptUiManifestSupport liveManifest;

    @Autowired
    public StaticUiResourceConfig(
            @Value("${npdev.static-ui.path:" + STATIC_UI_PATH_DEFAULT + "}") String staticUiPath,
            @Value("${npdev.static-ui.cache-seconds:" + CACHE_SECONDS_DEFAULT + "}") int cacheSeconds,
            LiveConceptUiManifestSupport liveManifest
    ) {
        this.staticUiPath = staticUiPath;
        this.cacheSeconds = Math.max(0, cacheSeconds);
        this.liveManifest = liveManifest;
    }

    /** With no live additions to serve. */
    StaticUiResourceConfig(String staticUiPath, int cacheSeconds) {
        this(staticUiPath, cacheSeconds, new LiveConceptUiManifestSupport());
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        List<String> locations = new ArrayList<>();
        locations.add("file:" + externalLocation() + "/");
        locations.addAll(DEFAULT_CLASSPATH_LOCATIONS);
        locations.add(FALLBACK_LOCATION);
        String[] resolved = locations.toArray(new String[0]);

        // Last-Modified is on by default; the ETag (modified time + size) lets a revalidation answer 304 even where the
        // modified time alone is coarse. The more specific patterns below win over "/**" (Spring orders by specificity).
        registry.addResourceHandler(revalidatePatterns())
                .addResourceLocations(resolved)
                .setCacheControl(CacheControl.noCache())
                .setEtagGenerator(StaticUiResourceConfig::etag)
                .resourceChain(false)
                .addTransformer(this::withLiveAdditions);
        registry.addResourceHandler("/**")
                .addResourceLocations(resolved)
                .setCacheControl(cacheSeconds == 0 ? CacheControl.noCache() : CacheControl.maxAge(Duration.ofSeconds(cacheSeconds)))
                .setEtagGenerator(StaticUiResourceConfig::etag);
    }

    /** {@code /npdev-sw.js} plus every {@code *.html}, {@code *.htm} and {@code *.json} up to {@link #REVALIDATE_MAX_DEPTH} levels deep. */
    static String[] revalidatePatterns() {
        List<String> patterns = new ArrayList<>();
        patterns.add(SERVICE_WORKER_PATH);
        for (String extension : List.of("html", "htm", "json")) {
            for (int depth = 0; depth <= REVALIDATE_MAX_DEPTH; depth++) {
                patterns.add("/" + "*/".repeat(depth) + "*." + extension);
            }
        }
        return patterns.toArray(new String[0]);
    }

    private Resource withLiveAdditions(HttpServletRequest request, Resource resource, ResourceTransformerChain chain)
            throws IOException {
        Resource found = chain.transform(request, resource);
        if (!request.getRequestURI().endsWith("/npdev-business-ui/generated-ui-manifest.json")) {
            return found;
        }
        byte[] onDisk = found.getContentAsByteArray();
        byte[] served = liveManifest.served(onDisk);
        return served == onDisk ? found : new TransformedResource(found, served);
    }

    private static String etag(Resource resource) {
        try {
            // Weak on purpose: Tomcat does not compress a response that carries a strong ETag.
            if (resource instanceof TransformedResource merged) {
                // The file's time does not change when only the live additions do.
                return "W/\"m" + Integer.toHexString(Arrays.hashCode(merged.getByteArray())) + "-"
                        + Long.toHexString(merged.contentLength()) + "\"";
            }
            return "W/\"" + Long.toHexString(resource.lastModified()) + "-" + Long.toHexString(resource.contentLength()) + "\"";
        } catch (IOException unreadable) {
            return null; // no ETag; Last-Modified (when known) still answers conditional requests
        }
    }

    private String externalLocation() {
        Path resolved = Paths.get(staticUiPath).toAbsolutePath().normalize();
        return resolved.toString().replace('\\', '/');
    }
}
