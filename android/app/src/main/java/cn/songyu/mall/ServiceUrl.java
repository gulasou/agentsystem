package cn.songyu.mall;

import java.net.URI;
import java.net.URISyntaxException;

final class ServiceUrl {
    static final boolean SWITCH = BuildConfig.DEBUG && BuildConfig.ALLOW_ENV_SWITCH;
    static final String KEY = "debug_base_url";

    static boolean valid(String value) {
        try {
            URI uri = new URI(value);
            String host = uri.getHost();
            if (host == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")) return false;
            return "https".equals(uri.getScheme()) || (SWITCH && "http".equals(uri.getScheme())
                    && ("127.0.0.1".equals(host) || "10.0.2.2".equals(host) || "localhost".equals(host)));
        } catch (URISyntaxException ignored) {
            return false;
        }
    }
}
