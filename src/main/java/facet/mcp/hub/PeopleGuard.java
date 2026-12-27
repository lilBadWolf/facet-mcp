package facet.mcp.hub;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * The People catalog (faces, their pictures, voices and their recordings, and what the Facets
 * remember about each person) the room memory's switches (/rooms), and the
 * dashboard's numbers and /stats (the latest calls carry what was asked) need the admin endpoint's key: Authorization: Bearer <key>, or
 * ?key= for a picture or recording the page shows with an img or audio tag. Left open are the two
 * calls each Facet makes with no admin key: POST /faces/identify and POST /voices/identify, which
 * only answer who is in a picture or a recording.
 *
 * A server without a keyed endpoint (no key file in mcp.hub.profiles) leaves it all open.
 */
@Configuration
public class PeopleGuard implements WebMvcConfigurer, HandlerInterceptor {

    private final byte[] adminKey;            // null: this server has no keyed endpoint

    public PeopleGuard(ToolHub hub) {
        ToolHub.Profile keyed = hub.profiles().stream().filter(p -> p.keyFile() != null && !p.keyFile().isBlank())
                .sorted((a, b) -> Boolean.compare(!"admin".equals(a.name()), !"admin".equals(b.name()))).findFirst().orElse(null);
        this.adminKey = keyed == null ? null
                : ToolHubConfig.loadOrCreateKey(Path.of(keyed.keyFile())).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this)
                .addPathPatterns("/faces", "/faces/**", "/memories", "/memories/**", "/voices", "/voices/**", "/rooms", "/rooms/**",
                        "/dashboard/**", "/stats", "/music/copy")
                .excludePathPatterns("/faces/identify", "/voices/identify");
    }

    @Override
    public boolean preHandle(HttpServletRequest r, HttpServletResponse w, Object handler) throws Exception {
        if (adminKey == null || "OPTIONS".equals(r.getMethod()) || allowed(r)) return true;
        w.setStatus(401);
        w.setContentType("application/json");
        w.getWriter().write("{\"said\":\"That needs the tool server's admin key.\"}");
        return false;
    }

    private boolean allowed(HttpServletRequest r) {
        String auth = r.getHeader("Authorization");
        String got = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).strip() : r.getParameter("key");
        return got != null && MessageDigest.isEqual(adminKey, got.getBytes(StandardCharsets.UTF_8));
    }
}
