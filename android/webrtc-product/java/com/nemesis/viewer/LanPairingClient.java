package com.nemesis.viewer;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.security.KeyStore;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

/** One-time HTTPS PIN exchange. Returned credentials must be stored by the caller in protected storage. */
public final class LanPairingClient {
    private static final int MAX_RESPONSE = 1024;
    private final URL endpoint;
    private final SSLSocketFactory sockets;
    private final Discovery.NetworkRoute selectedRoute;
    private final RouteResolver routeResolver;

    public LanPairingClient(String endpoint, KeyStore enrolledTrust,
                            Discovery.NetworkRoute selectedRoute) throws Exception {
        this(endpoint, enrolledTrust, requireEligibleRoute(endpoint, selectedRoute),
                (host, interfaceName) -> Discovery.routeForHost(host, interfaceName));
    }

    /** Route resolver injection is package-private for localhost tests; product callers use the OS route table. */
    LanPairingClient(String endpoint, KeyStore enrolledTrust, Discovery.NetworkRoute selectedRoute,
                     RouteResolver routeResolver) throws Exception {
        URL parsed = new URL(endpoint);
        if (!"https".equals(parsed.getProtocol()) || parsed.getUserInfo() != null ||
                parsed.getQuery() != null || parsed.getRef() != null || !"/v1/pair".equals(parsed.getPath()) ||
                enrolledTrust == null || !privateIPv4OrLoopback(parsed.getHost()) || selectedRoute == null ||
                routeResolver == null) {
            throw new IllegalArgumentException(
                    "Private HTTPS pairing endpoint, enrolled trust, and selected route are required");
        }
        sockets = LanOfferClient.boundTlsSocketFactory(enrolledTrust, selectedRoute.localAddress());
        this.selectedRoute = selectedRoute;
        this.routeResolver = routeResolver;
        this.endpoint = parsed;
    }

    private static Discovery.NetworkRoute requireEligibleRoute(String endpoint,
                                                                Discovery.NetworkRoute selectedRoute)
            throws Exception {
        URL parsed = new URL(endpoint);
        if (selectedRoute == null || !selectedRoute.eligible() || !selectedRoute.containsHost(parsed.getHost())) {
            throw new IllegalArgumentException("Select an active private route containing the sender");
        }
        return selectedRoute;
    }

    interface RouteResolver {
        Discovery.NetworkRoute routeForHost(String host, String interfaceName) throws IOException;
    }

    /**
     * Fetch the candidate public leaf on first use. This
     * performs a TLS handshake, sends no HTTP request or credentials and does
     * not enroll or change any trust store. Pair over this exact leaf and persist it only
     * after the operator-issued PIN exchange succeeds.
     */
    public static X509Certificate fetchSenderCertificate(String host, int port,
                                                          Discovery.NetworkRoute route) throws Exception {
        if (port != Discovery.SECURE_HTTPS_PORT || route == null || !route.eligible() ||
                !canonicalPrivateIPv4(host) || !route.containsHost(host)) {
            throw new IllegalArgumentException("Select a private HTTPS sender on the chosen route");
        }
        return fetchSenderCertificate(host, port, route,
                (address, name) -> Discovery.routeForHost(address, name));
    }

    // The route resolver is injectable only for isolated localhost TLS tests.
    static X509Certificate fetchSenderCertificate(String host, int port, Discovery.NetworkRoute route,
                                                   RouteResolver resolver) throws Exception {
        if (route == null || resolver == null || port < 1 || port > 65535 ||
                !(canonicalPrivateIPv4(host) || "127.0.0.1".equals(host))) {
            throw new IllegalArgumentException("Numeric private sender and selected route required");
        }
        requireRoute(host, route, resolver);
        final X509Certificate[] observed = new X509Certificate[1];
        X509TrustManager candidateOnly = new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException { throw new CertificateException("Client certificates not accepted"); }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length != 1 || chain[0] == null) {
                    throw new CertificateException("A self-signed sender certificate is required");
                }
                X509Certificate leaf = chain[0];
                try {
                    leaf.checkValidity();
                    if (!leaf.getSubjectX500Principal().equals(leaf.getIssuerX500Principal())) {
                        throw new CertificateException("Sender certificate must be self-signed");
                    }
                    leaf.verify(leaf.getPublicKey());
                    Collection<List<?>> names = leaf.getSubjectAlternativeNames();
                    boolean matches = false;
                    if (names != null) for (List<?> name : names) {
                        if (name.size() >= 2 && Integer.valueOf(7).equals(name.get(0)) &&
                                host.equals(name.get(1))) matches = true;
                    }
                    if (!matches) throw new CertificateException("Sender certificate IP SAN mismatch");
                    List<String> usage = leaf.getExtendedKeyUsage();
                    if (usage != null && !usage.contains("1.3.6.1.5.5.7.3.1") &&
                            !usage.contains("2.5.29.37.0")) {
                        throw new CertificateException("Sender certificate is not valid for TLS servers");
                    }
                    observed[0] = leaf;
                } catch (GeneralSecurityException invalid) {
                    throw new CertificateException("Invalid sender certificate", invalid);
                }
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{candidateOnly}, null);
        InetAddress local = InetAddress.getByName(route.localAddress());
        try (Socket raw = new Socket()) {
            raw.bind(new InetSocketAddress(local, 0));
            raw.connect(new InetSocketAddress(InetAddress.getByName(host), port), 3000);
            raw.setSoTimeout(4000);
            SSLSocketFactory bound = new LanOfferClient.BoundTlsSockets(context.getSocketFactory(), local);
            try (SSLSocket tls = (SSLSocket) bound.createSocket(raw, host, port, true)) {
                tls.setSoTimeout(4000);
                tls.startHandshake();
            }
        }
        requireRoute(host, route, resolver);
        if (observed[0] == null) throw new IOException("No sender certificate was received");
        return observed[0];
    }

    private static boolean canonicalPrivateIPv4(String host) {
        return privateIPv4OrLoopback(host) && !host.startsWith("127.");
    }

    private static void requireRoute(String host, Discovery.NetworkRoute route, RouteResolver resolver)
            throws IOException {
        Discovery.NetworkRoute current = resolver.routeForHost(host, route.interfaceName());
        if (!route.sameRoute(current)) throw new IOException("Selected private route changed");
    }

    /** Encode only the public certificate for the existing pinned enrollment store. */
    public static String certificatePem(X509Certificate certificate) throws GeneralSecurityException {
        byte[] bytes = certificate.getEncoded();
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder out = new StringBuilder("-----BEGIN CERTIFICATE-----\n");
        int column = 0;
        for (int i = 0; i < bytes.length; i += 3) {
            int a = bytes[i] & 255;
            int b = i + 1 < bytes.length ? bytes[i + 1] & 255 : 0;
            int c = i + 2 < bytes.length ? bytes[i + 2] & 255 : 0;
            out.append(alphabet.charAt(a >>> 2));
            out.append(alphabet.charAt(((a & 3) << 4) | (b >>> 4)));
            out.append(i + 1 < bytes.length ? alphabet.charAt(((b & 15) << 2) | (c >>> 6)) : '=');
            out.append(i + 2 < bytes.length ? alphabet.charAt(c & 63) : '=');
            column += 4;
            if (column == 64) { out.append('\n'); column = 0; }
        }
        if (column != 0) out.append('\n');
        return out.append("-----END CERTIFICATE-----\n").toString();
    }

    public Result pair(String pin) throws IOException {
        byte[] body = pairingRequest(pin);
        requireSelectedRoute();
        HttpsURLConnection connection = (HttpsURLConnection) endpoint.openConnection(Proxy.NO_PROXY);
        connection.setSSLSocketFactory(sockets);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(4000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Origin", origin(endpoint));
        connection.setRequestProperty("Cache-Control", "no-store");
        // Initial device preferences only. Never sent during reconnect or offers.
        connection.setRequestProperty("X-Naru-Mirror-Receiver", "Gen5W");
        try {
            try (OutputStream out = connection.getOutputStream()) { out.write(body); }
            int status = connection.getResponseCode();
            if (status != 200) throw new PairingRejectedException(status);
            String contentType = connection.getContentType();
            if (contentType == null || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].trim())) {
                throw new IOException("pairing response type is invalid");
            }
            byte[] response = readBounded(connection.getInputStream());
            requireSelectedRoute();
            return parsePairingResponse(response);
        } finally {
            connection.disconnect();
        }
    }

    private void requireSelectedRoute() throws IOException {
        Discovery.NetworkRoute current = routeResolver.routeForHost(endpoint.getHost(), selectedRoute.interfaceName());
        if (current == null || !selectedRoute.sameRoute(current) ||
                !selectedRoute.localAddress().equals(current.localAddress())) {
            throw new IOException("Selected private route changed; pairing was not sent on another interface");
        }
    }

    static byte[] pairingRequest(String pin) throws IOException {
        String digits;
        try {
            digits = normalizePin(pin);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("pairing PIN is invalid");
        }
        return ("{\"pin\":\"" + digits + "\"}").getBytes("UTF-8");
    }

    static Result parsePairingResponse(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length > MAX_RESPONSE) throw new IOException("pairing response too large");
        Map<String, String> fields = parseResponse(bytes);
        if (!"1".equals(fields.get("schema")) ||
                !canonicalDeviceId(fields.get("device_id")) ||
                !LanOfferClient.isCanonicalBearer(fields.get("credential"))) {
            throw new IOException("pairing response is invalid");
        }
        return new Result(fields.get("device_id"), fields.get("credential"));
    }

    public static String normalizePin(String value) {
        if (value == null) throw new IllegalArgumentException("Enter the current pairing PIN");
        if (!value.matches("[0-9]{4}")) {
            throw new IllegalArgumentException("Enter the four-digit pairing PIN");
        }
        return value;
    }

    private static String origin(URL url) {
        int port = url.getPort();
        return "https://" + url.getHost() + (port == -1 || port == 443 ? "" : ":" + port);
    }

    private static boolean privateIPv4OrLoopback(String value) {
        if (value == null) return false;
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}")) return false;
            octets[i] = Integer.parseInt(parts[i]);
            if (octets[i] > 255) return false;
        }
        return octets[0] == 127 || octets[0] == 10 || octets[0] == 192 && octets[1] == 168 ||
                octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31;
    }

    private static boolean canonicalDeviceId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{21}[AQgw]");
    }

    // Go's encoder emits a compact object with exactly three ASCII values. Reject
    // escaped/duplicate/unknown fields instead of implementing permissive JSON.
    private static Map<String, String> parseResponse(byte[] bytes) throws IOException {
        String text = new String(bytes, "UTF-8");
        Cursor cursor = new Cursor(text);
        Map<String, String> fields = new HashMap<>();
        cursor.space(); cursor.take('{'); cursor.space();
        while (cursor.peek() != '}') {
            String key = cursor.string(); cursor.space(); cursor.take(':'); cursor.space();
            String value = "schema".equals(key) ? cursor.number() : cursor.string();
            if (fields.put(key, value) != null || fields.size() > 3) throw new IOException("pairing response is invalid");
            cursor.space();
            if (cursor.peek() == ',') {
                cursor.take(','); cursor.space();
                if (cursor.peek() == '}') throw new IOException("pairing response is invalid");
                continue;
            }
            break;
        }
        cursor.take('}'); cursor.space();
        if (!cursor.done() || fields.size() != 3 || !fields.keySet().contains("schema") ||
                !fields.keySet().contains("device_id") || !fields.keySet().contains("credential")) {
            throw new IOException("pairing response is invalid");
        }
        return fields;
    }

    private static final class Cursor {
        final String text; int at;
        Cursor(String text) { this.text = text; }
        void space() { while (at < text.length() && (text.charAt(at) == ' ' || text.charAt(at) == '\n' ||
                text.charAt(at) == '\r' || text.charAt(at) == '\t')) at++; }
        char peek() throws IOException { if (at >= text.length()) throw new IOException("pairing response is invalid"); return text.charAt(at); }
        void take(char expected) throws IOException { if (peek() != expected) throw new IOException("pairing response is invalid"); at++; }
        boolean done() { return at == text.length(); }
        String string() throws IOException {
            take('"'); int start = at;
            while (at < text.length() && text.charAt(at) != '"') {
                char c = text.charAt(at++);
                if (c < 0x20 || c == '\\' || c > 0x7e) throw new IOException("pairing response is invalid");
            }
            if (at >= text.length()) throw new IOException("pairing response is invalid");
            String result = text.substring(start, at); at++; return result;
        }
        String number() throws IOException {
            int start = at;
            while (at < text.length() && text.charAt(at) >= '0' && text.charAt(at) <= '9') at++;
            if (start == at) throw new IOException("pairing response is invalid");
            return text.substring(start, at);
        }
    }

    private static byte[] readBounded(InputStream input) throws IOException {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[256]; int count;
            while ((count = in.read(buffer)) != -1) {
                if (out.size() + count > MAX_RESPONSE) throw new IOException("pairing response too large");
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }
    }

    public static final class Result {
        public final String deviceId;
        public final String credential;
        Result(String deviceId, String credential) {
            this.deviceId = deviceId; this.credential = credential;
        }
    }

    public static final class PairingRejectedException extends IOException {
        public final int status;
        PairingRejectedException(int status) { super("sender rejected pairing"); this.status = status; }
    }

}
