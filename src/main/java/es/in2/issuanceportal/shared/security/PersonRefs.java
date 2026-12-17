package es.in2.issuanceportal.shared.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The opaque reference of the person behind a certificate or DNIe login, which the Wallet Unit Service uses to tell
 * whether two accounts belong to the same person: lowercase hex SHA-256 of {@code eudistack-wallet-person}, {@code iss}
 * and {@code sub}, each followed by a NUL byte except the last. It is stable for the same login and gives nothing of it.
 */
public final class PersonRefs {

    private static final byte[] PREFIX = "eudistack-wallet-person".getBytes(StandardCharsets.UTF_8);

    private PersonRefs() {
    }

    public static String of(String issuer, String subject) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(PREFIX);
            digest.update((byte) 0);
            digest.update(issuer.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(subject.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}
