package com.zynckle.api.notification;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class WebPushTest {
    private static byte[] b64(String s) { return Base64.getUrlDecoder().decode(s); }

    /** The worked example in RFC 8291, section 5. */
    @Test
    void encryptionMatchesTheRfcExample() throws Exception {
        String senderPublic = "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8";
        KeyPair sender = new KeyPair(WebPush.publicKey(b64(senderPublic)), WebPush.privateKey(b64("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")));
        byte[] message = WebPush.encrypt("When I grow up, I want to be a watermelon".getBytes(StandardCharsets.UTF_8),
            b64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"), b64("BTBZMqHH6r4Tts7J_aSIgg"), sender, b64("DGv6ra1nlYgDCS1FRnbzlw"));
        assertEquals("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
            Base64.getUrlEncoder().withoutPadding().encodeToString(message));
    }

    @Test
    void onlyRealPushServicesAreContacted() {
        assertTrue(WebPush.isPushService("https://fcm.googleapis.com/fcm/send/abc"));
        assertTrue(WebPush.isPushService("https://updates.push.services.mozilla.com/wpush/v2/abc"));
        for (String bad : new String[]{ "http://fcm.googleapis.com/x", "https://localhost/x", "https://169.254.169.254/latest", "https://evil.example/fcm.googleapis.com",
            "https://fcm.googleapis.com.evil.example/x", "https://fcm.googleapis.com@evil.example/x", "https://fcm.googleapis.com:8443/x", "not a url" })
            assertFalse(WebPush.isPushService(bad), bad);
    }

    @Test
    void keysOffTheCurveAreRejected() {
        byte[] point = b64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4");
        point[64] ^= 1;
        assertThrows(java.security.InvalidKeyException.class, () -> WebPush.publicKey(point));
    }
}
