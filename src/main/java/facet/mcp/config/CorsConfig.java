package facet.mcp.config;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lets Facet's web pages, wherever on the home network they're served from, call this server.
 *
 * Allowed: this machine, .local names and private addresses (10.x, 172.16-31.x, 192.168.x), so it
 * works on any home network without setting one up, and no website on the internet can drive the
 * tools from a visitor's browser. The host is read from the origin, not matched as text:
 * "http://192.168.1.evil.example" is a name, not an address. mcp.cors.home-network=false turns
 * that off; mcp.cors.allowed-origin-patterns adds others (a Facet behind your own domain).
 */
@Configuration
public class CorsConfig {

    private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");

    /** True for an origin on this machine or the home network. */
    static boolean home(String origin) {
        URI u;
        try {
            u = URI.create(origin.strip());
        } catch (IllegalArgumentException e) {
            return false;
        }
        String host = u.getHost(), scheme = u.getScheme();
        if (host == null || !("http".equals(scheme) || "https".equals(scheme))) return false;
        host = host.toLowerCase(Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local") || host.equals("[::1]")) return true;
        Matcher m = IPV4.matcher(host);
        if (!m.matches()) return false;
        int a = Integer.parseInt(m.group(1)), b = Integer.parseInt(m.group(2));
        return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31);
    }

    /** The configured patterns, and the home network. */
    static CorsConfiguration rules(boolean homeNetwork, List<String> patterns) {
        CorsConfiguration cors = new CorsConfiguration() {
            @Override
            public String checkOrigin(String origin) {
                if (homeNetwork && origin != null && home(origin)) return origin;
                return super.checkOrigin(origin);
            }
        };
        cors.setAllowedOriginPatterns(patterns);
        cors.setAllowedMethods(List.of("GET", "POST", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("*"));
        cors.setExposedHeaders(List.of("Mcp-Session-Id"));
        cors.setMaxAge(3600L);
        return cors;
    }

    @Bean
    public FilterRegistrationBean<CorsFilter> mcpCorsFilter(Environment env) {
        List<String> patterns = Binder.get(env)
                .bind("mcp.cors.allowed-origin-patterns", Bindable.listOf(String.class)).orElse(List.of());
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**",
                rules(env.getProperty("mcp.cors.home-network", Boolean.class, true), patterns));
        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(new CorsFilter(source));
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }
}
