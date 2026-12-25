package com.finalexec.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The profile an app starts with on a developer's machine must not make Spring log request bodies. */
class ShippedLogLevelsTest {

    @Test
    void theDevProfileKeepsSpringWebAboveDebug() throws Exception {
        int levels = 0;
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("dev", new ClassPathResource("application-dev.yml"))) {
            for (String name : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
                if (!name.startsWith("logging.level.")) {
                    continue;
                }
                levels++;
                String logger = name.substring("logging.level.".length());
                boolean coversSpringWeb = logger.equals("root") || logger.equals("web")
                        || "org.springframework.web".startsWith(logger) || logger.startsWith("org.springframework.web");
                String level = String.valueOf(source.getProperty(name)).toUpperCase(Locale.ROOT);
                assertFalse(coversSpringWeb && List.of("DEBUG", "TRACE", "ALL").contains(level), name + "=" + level);
            }
        }
        assertTrue(levels > 0, "application-dev.yml has no logging.level at all");
    }
}
