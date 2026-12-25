package facet.mcp.tools;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * Refuses URLs that point into the home network or the machine itself, so a tool that
 * fetches pages can be offered to any bot without becoming a way into the LAN.
 */
public final class SafeUrl {

    private SafeUrl() {}

    public static URI check(String url) throws UnknownHostException {
        URI u;
        try {
            u = URI.create(url.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("That isn't a valid web address.");
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("Only http and https addresses can be read.");
        }
        String host = u.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("That address has no host.");
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home")
                || h.endsWith(".internal") || h.endsWith(".localdomain") || !h.contains(".") && !h.contains(":")) {
            throw new IllegalArgumentException("Addresses on the local network can't be read.");
        }
        for (InetAddress a : InetAddress.getAllByName(host)) {
            if (isPrivate(a)) throw new IllegalArgumentException("Addresses on the local network can't be read.");
        }
        return u;
    }

    static boolean isPrivate(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isMulticastAddress()) return true;
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
            return b0 == 0 || (b0 == 100 && b1 >= 64 && b1 <= 127)     // carrier-grade NAT / Tailscale
                    || (b0 == 169 && b1 == 254) || (b0 == 192 && b1 == 0 && (b[2] & 0xff) == 0)
                    || b0 >= 224;
        }
        if (a instanceof Inet6Address) {
            return (b[0] & 0xfe) == 0xfc;                                 // unique local fc00::/7
        }
        return false;
    }
}
