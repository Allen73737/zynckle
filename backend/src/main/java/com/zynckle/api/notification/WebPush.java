package com.zynckle.api.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zynckle.api.ai.AiSettings;
import com.zynckle.api.common.ApiException;
import com.zynckle.api.security.AuthService;
import com.zynckle.api.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Web Push (RFC 8030/8291/8292): notifications that arrive even when no Zynckle tab is open.
 * Payloads are encrypted for the browser, so the push service only relays ciphertext. A subscription
 * belongs to a sign-in session: signing out, revoking or expiry stops its pushes.
 */
@Component
public class WebPush {
    private static final Logger log = LoggerFactory.getLogger(WebPush.class);
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder UNB64 = Base64.getUrlDecoder();
    /** The endpoint comes from the client, so only real push services are contacted (no SSRF). */
    private static final List<String> SERVICES = List.of("fcm.googleapis.com", ".push.services.mozilla.com", ".notify.windows.com", ".push.apple.com");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final String subject;
    private final KeyPair vapid;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(); // never follows redirects

    public WebPush(JdbcTemplate jdbc, ObjectMapper json, AiSettings settings) throws Exception {
        this.jdbc = jdbc;
        this.json = json;
        // Push services want a contact; http://localhost is not accepted as one.
        this.subject = settings.publicUrl().startsWith("https://") ? settings.publicUrl() : "mailto:admin@example.com";
        this.vapid = loadKeys(Path.of("data", ".vapid"));
    }

    public String publicKey() { return B64.encodeToString(point((ECPublicKey) vapid.getPublic())); }

    public void subscribe(CurrentUser me, String endpoint, String p256dh, String auth) {
        if (!isPushService(endpoint)) throw new ApiException(400, "That is not a supported push service");
        try {
            if (UNB64.decode(auth).length != 16) throw new IllegalArgumentException();
            publicKey(UNB64.decode(p256dh));
        } catch (Exception e) { throw new ApiException(400, "The push subscription is invalid"); }
        String id = AuthService.sha256(endpoint);
        // One row per browser: whoever signed in last on it receives its notifications.
        jdbc.update("DELETE FROM push_subscription WHERE id = ?", id);
        jdbc.update("INSERT INTO push_subscription (id, user_id, session_id, endpoint, p256dh, auth) VALUES (?, ?, ?, ?, ?, ?)", id, me.userId(), me.sessionId(), endpoint, p256dh, auth);
    }

    public void unsubscribe(CurrentUser me, String endpoint) {
        jdbc.update("DELETE FROM push_subscription WHERE id = ? AND user_id = ?", AuthService.sha256(endpoint), me.userId());
    }

    /** Best effort: a push problem must never fail the action that caused the notification. */
    public void send(String userId, String id, String title, String body, String link) {
        try {
            jdbc.update("DELETE FROM push_subscription WHERE user_id = ? AND session_id NOT IN (SELECT id FROM user_session WHERE expires_at > CURRENT_TIMESTAMP)", userId);
            List<Map<String, Object>> subscriptions = jdbc.queryForList("SELECT * FROM push_subscription WHERE user_id = ?", userId);
            if (subscriptions.isEmpty()) return;
            // Push services cap a message near 4 KB; the full text is in the app.
            byte[] payload = json.writeValueAsBytes(Map.of("id", id, "title", cut(title, 200), "body", cut(body, 500), "link", Objects.toString(link, "")));
            for (Map<String, Object> s : subscriptions) deliver(s, payload);
        } catch (Exception e) { log.warn("Web push failed: {}", e.getMessage()); }
    }

    private void deliver(Map<String, Object> s, byte[] payload) throws Exception {
        String endpoint = (String) s.get("endpoint");
        KeyPair once = generate();
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        byte[] message = encrypt(payload, UNB64.decode((String) s.get("p256dh")), UNB64.decode((String) s.get("auth")), once, salt);
        http.sendAsync(HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(15))
                .header("TTL", "86400").header("Content-Encoding", "aes128gcm").header("Content-Type", "application/octet-stream")
                .header("Authorization", "vapid t=" + token(endpoint) + ", k=" + publicKey())
                .POST(HttpRequest.BodyPublishers.ofByteArray(message)).build(), HttpResponse.BodyHandlers.discarding())
            .thenAccept(r -> {
                if (r.statusCode() == 404 || r.statusCode() == 410) jdbc.update("DELETE FROM push_subscription WHERE id = ?", s.get("id")); // the browser unsubscribed
                else if (r.statusCode() >= 300) log.warn("Push service {} answered {}", URI.create(endpoint).getHost(), r.statusCode());
            })
            .exceptionally(e -> { log.warn("Push delivery failed: {}", e.getMessage()); return null; });
    }

    static boolean isPushService(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            String host = uri.getHost();
            return endpoint.length() <= 1000 && "https".equals(uri.getScheme()) && host != null && uri.getUserInfo() == null && uri.getPort() == -1
                && SERVICES.stream().anyMatch(s -> s.startsWith(".") ? host.endsWith(s) : host.equals(s));
        } catch (RuntimeException e) { return false; }
    }

    /** VAPID: a short ES256 token proving the push comes from the server the browser subscribed to. */
    private String token(String endpoint) throws Exception {
        URI uri = URI.create(endpoint);
        String claims = json.writeValueAsString(Map.of("aud", uri.getScheme() + "://" + uri.getHost(), "exp", Instant.now().getEpochSecond() + 43_200, "sub", subject));
        String unsigned = B64.encodeToString("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8)) + "." + B64.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
        signature.initSign(vapid.getPrivate());
        signature.update(unsigned.getBytes(StandardCharsets.UTF_8));
        return unsigned + "." + B64.encodeToString(signature.sign());
    }

    /** RFC 8291 message encryption, one aes128gcm record. */
    static byte[] encrypt(byte[] plain, byte[] receiver, byte[] auth, KeyPair sender, byte[] salt) throws Exception {
        KeyAgreement ecdh = KeyAgreement.getInstance("ECDH");
        ecdh.init(sender.getPrivate());
        ecdh.doPhase(publicKey(receiver), true);
        byte[] senderPoint = point((ECPublicKey) sender.getPublic());
        byte[] ikm = hkdf(auth, ecdh.generateSecret(), concat("WebPush: info\0".getBytes(StandardCharsets.US_ASCII), receiver, senderPoint), 32);
        byte[] key = hkdf(salt, ikm, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
        byte[] nonce = hkdf(salt, ikm, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] sealed = aes.doFinal(concat(plain, new byte[]{ 2 })); // 2 marks the last record
        return concat(salt, ByteBuffer.allocate(5).putInt(4096).put((byte) 65).array(), senderPoint, sealed);
    }

    /** HKDF-SHA256 for outputs of at most one block. */
    private static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int length) throws GeneralSecurityException {
        return Arrays.copyOf(hmac(hmac(salt, ikm), concat(info, new byte[]{ 1 })), length);
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] concat(byte[]... parts) {
        ByteBuffer out = ByteBuffer.allocate(Arrays.stream(parts).mapToInt(p -> p.length).sum());
        for (byte[] p : parts) out.put(p);
        return out.array();
    }

    // ---- P-256 keys ----------------------------------------------------------------------

    private static KeyPair generate() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    private static ECParameterSpec curve() throws GeneralSecurityException {
        AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
        p.init(new ECGenParameterSpec("secp256r1"));
        return p.getParameterSpec(ECParameterSpec.class);
    }

    /** Uncompressed point: 0x04, X, Y. */
    static PublicKey publicKey(byte[] raw) throws GeneralSecurityException {
        if (raw.length != 65 || raw[0] != 4) throw new InvalidKeyException("Not an uncompressed P-256 point");
        ECParameterSpec curve = curve();
        BigInteger x = new BigInteger(1, raw, 1, 32), y = new BigInteger(1, raw, 33, 32), p = ((ECFieldFp) curve.getCurve().getField()).getP();
        BigInteger right = x.pow(3).add(curve.getCurve().getA().multiply(x)).add(curve.getCurve().getB()).mod(p);
        if (x.compareTo(p) >= 0 || y.compareTo(p) >= 0 || !y.pow(2).mod(p).equals(right)) throw new InvalidKeyException("Point is not on the curve");
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), curve));
    }

    static PrivateKey privateKey(byte[] raw) throws GeneralSecurityException {
        return KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(new BigInteger(1, raw), curve()));
    }

    private static byte[] point(ECPublicKey key) {
        return concat(new byte[]{ 4 }, fixed(key.getW().getAffineX()), fixed(key.getW().getAffineY()));
    }

    private static byte[] fixed(BigInteger n) {
        byte[] raw = n.toByteArray(), out = new byte[32];
        int length = Math.min(32, raw.length);
        System.arraycopy(raw, raw.length - length, out, 32 - length, length);
        return out;
    }

    /** Browsers are bound to this key, so it is created once and kept beside the signing secret. */
    private static KeyPair loadKeys(Path file) throws Exception {
        if (Files.isRegularFile(file)) {
            String[] parts = Files.readString(file).trim().split("\\.");
            return new KeyPair(publicKey(UNB64.decode(parts[1])), KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(UNB64.decode(parts[0]))));
        }
        KeyPair keys = generate();
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, B64.encodeToString(keys.getPrivate().getEncoded()) + "." + B64.encodeToString(point((ECPublicKey) keys.getPublic())));
        } catch (IOException e) { throw new IllegalStateException("Could not store the push key in " + file, e); }
        return keys;
    }

    private static String cut(String value, int max) { return value == null ? "" : value.substring(0, Math.min(max, value.length())); }
}
