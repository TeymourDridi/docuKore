package com.docukore.cabinet.patient;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/** Signs an exact chart snapshot; it never grants permission to delete. */
@Component
class PatientDeletionConfirmation
{
    /** HMAC with a process-local key; a restart invalidates outstanding previews. */
    private static final String ALGORITHM = "HmacSHA256";
    /** Domain prefix for patient chart confirmations. */
    private static final byte[] PURPOSE = "docukore:patient-deletion:v1".getBytes(StandardCharsets.US_ASCII);
    /** Fixed length of a base64url-unpadded HMAC-SHA-256. */
    private static final int TOKEN_LENGTH = 43;
    /** Not persisted, configured, shared with browser clients or reused by authentication. */
    private final SecretKeySpec key;

    PatientDeletionConfirmation()
    {
        byte[] material = new byte[32];
        new SecureRandom().nextBytes(material);
        this.key = new SecretKeySpec(material, ALGORITHM);
    }

    String issue(UUID cabinetId, UUID patientId, byte[] fingerprint)
    {
        try
        {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            mac.update(PURPOSE);
            mac.update(ByteBuffer.allocate(4 * Long.BYTES)
                .putLong(cabinetId.getMostSignificantBits()).putLong(cabinetId.getLeastSignificantBits())
                .putLong(patientId.getMostSignificantBits()).putLong(patientId.getLeastSignificantBits()).array());
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(fingerprint));
        } catch (GeneralSecurityException failure)
        {
            throw new IllegalStateException("Deletion confirmation signing is unavailable");
        }
    }

    boolean matches(String token, UUID cabinetId, UUID patientId, byte[] fingerprint)
    {
        if (token.length() != TOKEN_LENGTH)
        {
            return false;
        }
        String expected = issue(cabinetId, patientId, fingerprint);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
            token.getBytes(StandardCharsets.UTF_8));
    }
}
