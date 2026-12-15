package com.nemesis.viewer.diagnostic;

import android.content.Context;
import android.content.SharedPreferences;
import com.nemesis.viewer.LanOfferClient;

/** App-private data only. Android backup is disabled in the product manifest. */
final class ViewerCredentialVault {
    private static final String PREFS = "paired_sender";
    private final SharedPreferences preferences, legacy;

    ViewerCredentialVault(Context context) {
        preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // Old identities must never silently enter first-use trust.
        legacy = context.getSharedPreferences("viewer_enrollment_v1", Context.MODE_PRIVATE);
    }

    void save(ProductConnection sender) {
        legacy.edit().clear().apply();
        preferences.edit().putString("host", sender.host).putString("port", sender.port)
                .putString("certificate_pem", sender.certificatePem).putString("device_id", sender.deviceId)
                .putString("route_interface", sender.routeInterface).putString("token", sender.bearer).apply();
    }

    synchronized Record load() throws Exception {
        String credential = preferences.getString("token", null);
        if (credential == null) {
            if (legacy.contains("credential_ciphertext")) throw new IllegalStateException("Pair again");
            return null;
        }
        String host = preferences.getString("host", "");
        String port = preferences.getString("port", "");
        String certificate = preferences.getString("certificate_pem", "");
        String deviceId = preferences.getString("device_id", "");
        String routeInterface = preferences.getString("route_interface", "");
        ProductConnection.endpoint(host, port);
        ProductConnection.trustStore(certificate, host);
        if (!LanOfferClient.isCanonicalBearer(credential) ||
                !deviceId.matches("[A-Za-z0-9_-]{21}[AQgw]")) {
            throw new IllegalStateException("Saved pairing is invalid");
        }
        return new Record(host, port, certificate, deviceId, credential, routeInterface);
    }

    synchronized void forget() {
        legacy.edit().clear().apply();
        preferences.edit().clear().apply();
    }

    static final class Record {
        final String host, port, certificatePem, deviceId, credential, routeInterface;
        Record(String host, String port, String certificatePem, String deviceId, String credential,
               String routeInterface) {
            this.host = host; this.port = port; this.certificatePem = certificatePem;
            this.deviceId = deviceId; this.credential = credential; this.routeInterface = routeInterface;
        }
    }
}
