package storeagent.identity;

import io.micrometer.core.aop.TimedAspect;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(
    exclude =
        org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration
            .class)
@EnableScheduling
public class IdentityApplication {
  public static void main(String[] args) throws Exception {
    if (args.length == 1 && ("schema".equals(args[0]) || "import-accounts".equals(args[0]))) {
      IdentityImport.run("import-accounts".equals(args[0]));
    } else {
      SpringApplication.run(IdentityApplication.class, args);
    }
  }

  @Bean
  TimedAspect timings(MeterRegistry meters) {
    return new TimedAspect(meters);
  }

  @Bean
  WebServerFactoryCustomizer<TomcatServletWebServerFactory> engineDirectory(
      @Value("${DIRECTORY_PORT}") int port) {
    return server -> {
      Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
      connector.setPort(port);
      connector.setProperty("address", "127.0.0.1");
      server.addAdditionalTomcatConnectors(connector);
    };
  }
}
