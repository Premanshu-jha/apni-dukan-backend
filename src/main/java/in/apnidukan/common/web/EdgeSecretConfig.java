package in.apnidukan.common.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.Arrays;

/** Puts {@link EdgeSecretFilter} first, ahead of CORS, Spring Security and every other filter. */
@Configuration
public class EdgeSecretConfig {

    @Bean
    public EdgeSecretFilter edgeSecretFilter(@Value("${app.edge.secret:}") String secret,
                                             @Value("${app.edge.enforce:true}") boolean enforce,
                                             @Value("${app.cors.allowed-origins}") String origins) {
        // The same list as SecurityConfig's CORS: the refusal carries CORS headers only for these addresses
        return new EdgeSecretFilter(secret, enforce, Arrays.stream(origins.split(","))
                .map(String::trim).filter(o -> !o.isEmpty()).toList());
    }

    @Bean
    public FilterRegistrationBean<EdgeSecretFilter> edgeSecretFilterRegistration(EdgeSecretFilter filter) {
        FilterRegistrationBean<EdgeSecretFilter> bean = new FilterRegistrationBean<>(filter);
        bean.addUrlPatterns("/*");
        bean.setName("edgeSecret");
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }
}
