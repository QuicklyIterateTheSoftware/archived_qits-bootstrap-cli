package eu.wohlben.qits.cli.bootstrap.api;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

/**
 * qits-maintenance: the service that tracks every repository's pins and the newest version of
 * what each pin names. The bootstrap reads one repository's pins from it, to wait until it has
 * taken in what the train released (qits-4061).
 */
public class MaintenanceApi {

    private final Http http;
    private final Supplier<String> base;
    private final Supplier<String> bearer;

    /** @param maintenanceUrl scheme, host and port with no path */
    public MaintenanceApi(Http http, String maintenanceUrl, Supplier<String> bearer) {
        this(http, () -> maintenanceUrl, bearer);
    }

    /** @param maintenanceUrl where to dial, asked per call — see {@link EdgeAddresses#route} */
    public MaintenanceApi(Http http, Supplier<String> maintenanceUrl, Supplier<String> bearer) {
        this.http = http;
        this.base = maintenanceUrl;
        this.bearer = bearer;
    }

    /** Where the next call goes. */
    public String base() {
        String url = base.get();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private Map<String, String> headers() {
        String token = bearer.get();
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("no bearer to present to qits-maintenance — every "
                    + "call here needs the bootstrap's own machine token, and none was minted");
        }
        return Map.of("Authorization", "Bearer " + token);
    }

    /**
     * One repository's pins, each with the newest version maintenance knows ({@code latest}).
     * A 404 means maintenance has not scanned the repository yet.
     */
    public Http.Response repository(String name) {
        return http.get(base() + "/maintenance/api/repositories/"
                + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"), headers());
    }
}
