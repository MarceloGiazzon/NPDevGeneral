package com.finalexec.config;

import org.apache.catalina.Host;
import org.apache.catalina.core.StandardHost;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * F5e: installs {@link BrandedErrorReportValve} as the embedded Tomcat host's error report valve, so an error Tomcat
 * answers by itself (a request refused before it reaches Spring, e.g. {@code /%00}) shows the app's own error page
 * instead of Tomcat's unbranded one. The valve instance is added to the host pipeline AND named as the host's
 * errorReportValveClass: StandardHost only adds its default ErrorReportValve when no valve of the named class is
 * already in the pipeline, so the stock one is never installed next to it.
 */
@Configuration
public class BrandedErrorPageConfig {

    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> brandedTomcatErrorReport() {
        return factory -> factory.addContextCustomizers(context -> {
            if (context.getParent() instanceof Host host) {
                if (host instanceof StandardHost standardHost) {
                    standardHost.setErrorReportValveClass(BrandedErrorReportValve.class.getName());
                }
                host.getPipeline().addValve(new BrandedErrorReportValve());
            }
        });
    }
}
