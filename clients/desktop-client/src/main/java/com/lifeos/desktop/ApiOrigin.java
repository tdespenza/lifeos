package com.lifeos.desktop;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** A canonical HTTPS origin for desktop requests. */
final class ApiOrigin {
    private final URI uri;

    private ApiOrigin(URI uri) {
        this.uri = uri;
    }

    static ApiOrigin parse(String value) {
        try {
            URI input = new URI(value);
            String path = input.getRawPath();
            int port = input.getPort();
            if (!"https".equalsIgnoreCase(input.getScheme()) || input.getHost() == null
                    || input.getRawUserInfo() != null || input.getRawQuery() != null
                    || input.getRawFragment() != null || (path != null && !path.isEmpty() && !"/".equals(path))
                    || port == 0 || port > 65535) {
                throw new IllegalArgumentException("Configure an absolute HTTPS API origin");
            }
            String host = input.getHost().toLowerCase(Locale.ROOT);
            return new ApiOrigin(new URI("https", null, host, port == 443 ? -1 : port, null, null, null));
        } catch (URISyntaxException | NullPointerException exception) {
            throw new IllegalArgumentException("Configure an absolute HTTPS API origin", exception);
        }
    }

    URI uri() {
        return uri;
    }
}
