package com.nemesis.viewer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class LanPairingContractTest {
    public static void main(String[] args) throws Exception {
        String request = new String(LanPairingClient.pairingRequest("0123"), StandardCharsets.UTF_8);
        check("{\"pin\":\"0123\"}".equals(request), "PIN request preserves leading zero");
        rejectRequest("123");
        rejectRequest("01234");
        rejectRequest("01-23");

        String credential = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        String good = "{\"schema\":1,\"device_id\":\"AAAAAAAAAAAAAAAAAAAAAA\",\"credential\":\"" +
                credential + "\"}";
        LanPairingClient.Result result = LanPairingClient.parsePairingResponse(
                good.getBytes(StandardCharsets.US_ASCII));
        check("AAAAAAAAAAAAAAAAAAAAAA".equals(result.deviceId) && credential.equals(result.credential),
                "paired device and credential must be verified");
        rejectResponse(good.replace("\"schema\":1", "\"schema\":2"));
        rejectResponse(good.substring(0, good.length() - 1) + ",\"client_type\":\"gen5w\"}");
        rejectResponse(good.replace(credential, "A"));
        rejectResponse(good.substring(0, good.length() - 1) + ",\"extra\":true}");
        char[] padding = new char[1025];
        Arrays.fill(padding, ' ');
        rejectResponse(good + new String(padding));
        System.out.println("LanPairingContractTest: PASS");
    }

    private static void rejectRequest(String pin) throws Exception {
        try {
            LanPairingClient.pairingRequest(pin);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("invalid PIN was accepted");
    }

    private static void rejectResponse(String response) throws Exception {
        try {
            LanPairingClient.parsePairingResponse(response.getBytes(StandardCharsets.US_ASCII));
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("non-Gen5W pairing response was accepted");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
