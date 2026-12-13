package tally.events;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * SSRF protection for webhook destinations. Merchants choose the URL, so without this a merchant
 * could make Tally POST to loopback services, the cloud metadata endpoint (169.254.169.254) or
 * anything on the private network (found in review, see CHANGELOG).
 *
 * Checked when an endpoint is created and again before every delivery, because DNS can change
 * after creation (rebinding). Private destinations are allowed only with
 * {@code tally.webhook-allow-private-hosts=true}, for local development and tests.
 */
public final class WebhookUrls {
    private WebhookUrls() {}

    /** Returns null if the URL may be called, otherwise the reason it may not. */
    public static String problem(String url, boolean allowPrivate) {
        URI u;
        try {
            u = URI.create(url);
        } catch (IllegalArgumentException e) {
            return "not a valid URL";
        }
        if (u.getScheme() == null || !(u.getScheme().equals("http") || u.getScheme().equals("https"))) {
            return "must be http or https";
        }
        if (u.getHost() == null) return "has no host";
        if (u.getUserInfo() != null) return "must not contain credentials";
        if (allowPrivate) return null;
        InetAddress[] addrs;
        try {
            addrs = InetAddress.getAllByName(u.getHost());
        } catch (UnknownHostException e) {
            return "host does not resolve";
        }
        for (InetAddress a : addrs) {
            if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                    || a.isMulticastAddress() || isUniqueLocalV6(a) || isCarrierGradeNat(a)) {
                return "resolves to a private or reserved address";
            }
        }
        return null;
    }

    private static boolean isUniqueLocalV6(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 16 && (b[0] & 0xfe) == 0xfc; // fc00::/7
    }

    private static boolean isCarrierGradeNat(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64; // 100.64.0.0/10
    }
}
