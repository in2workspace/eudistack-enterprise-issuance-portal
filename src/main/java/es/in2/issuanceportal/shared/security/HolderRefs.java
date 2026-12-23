package es.in2.issuanceportal.shared.security;

import es.in2.issuanceportal.session.api.HolderRef;
import es.in2.issuanceportal.shared.error.ProblemCode;
import es.in2.issuanceportal.shared.error.ProblemException;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/**
 * Gives the {@link HolderRef} of the holder of a validated token: HMAC-SHA256 of {@code iss} and {@code sub} under the
 * environment's key (design.md §3.2). The two are separated by a character that cannot be part of either, so
 * different pairs never give the same input. A token without {@code iss} or {@code sub} is unauthenticated.
 */
@Component
public class HolderRefs {

    private static final String ALGORITHM = "HmacSHA256";
    private static final byte SEPARATOR = 0;
    private static final byte[] PERSON_LABEL = "eudistack-wallet-person".getBytes(StandardCharsets.UTF_8);

    private final SecretKeySpec key;

    HolderRefs(HolderRefProperties properties) {
        this.key = new SecretKeySpec(properties.keyBytes(), ALGORITHM);
    }

    public HolderRef of(HolderPrincipal holder) {
        if (isBlank(holder.issuer()) || isBlank(holder.subject())) {
            // A token the Verifier signed always has both; one without them cannot be tied to a holder.
            throw new ProblemException(ProblemCode.UNAUTHENTICATED);
        }
        return HolderRef.of(HexFormat.of().formatHex(mac(null, holder.issuer(), holder.subject())));
    }

    /**
     * The opaque reference of the person behind a certificate or DNIe login, which the Wallet Unit Service uses to tell
     * whether two accounts belong to the same person: lowercase hex HMAC-SHA256, under the same key, of a fixed label,
     * {@code iss} and {@code sub}, separated as in {@link #of}. Keyed, so nobody who sees {@code sub} can compute it.
     * Rotating the key changes every reference: the wallet then treats each person as a new one.
     */
    public String personRefOf(HolderPrincipal holder) {
        if (isBlank(holder.issuer()) || isBlank(holder.subject())) {
            throw new ProblemException(ProblemCode.UNAUTHENTICATED);
        }
        return HexFormat.of().formatHex(mac(PERSON_LABEL, holder.issuer(), holder.subject()));
    }

    private byte[] mac(byte[] label, String issuer, String subject) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            if (label != null) {
                mac.update(label);
                mac.update(SEPARATOR);
            }
            mac.update(issuer.getBytes(StandardCharsets.UTF_8));
            mac.update(SEPARATOR);
            mac.update(subject.getBytes(StandardCharsets.UTF_8));
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is always available", e);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
