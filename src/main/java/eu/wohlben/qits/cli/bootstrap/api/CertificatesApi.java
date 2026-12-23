package eu.wohlben.qits.cli.bootstrap.api;

import java.util.Map;
import java.util.function.Supplier;

/**
 * qits-certificates: the service that orders the platform's public certificate. The bootstrap asks
 * it one question, what it holds, before the first seed deploy (qits-4836).
 */
public class CertificatesApi {

    private final Http http;
    private final String base;
    private final Supplier<String> bearer;

    /** @param certificatesUrl with the {@code /certificates} prefix, on the internal address */
    public CertificatesApi(Http http, String certificatesUrl, Supplier<String> bearer) {
        this.http = http;
        this.base = certificatesUrl;
        this.bearer = bearer;
    }

    /**
     * The certificate served: its names, its end, and whether it is the temporary one or staging's.
     * It names no key, so unlike the certificate itself it is answered without TLS.
     */
    public Http.Response publicCertificateStatus() {
        return http.get(base + "/api/public-certificate/status",
                Map.of("Authorization", "Bearer " + bearer.get()));
    }
}
