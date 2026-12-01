package com.docflow.signatures;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * A minimal self-signed X.509 certificate for an Ed25519 key pair.
 *
 * <p>Why it exists: a PKCS#12 keystore stores a private key only together with a certificate, and
 * the JDK can create keys and keystores, but not certificates (keytool can, through internal
 * classes). Rather than add a crypto library for this one step, we write the certificate ourselves.
 * It is small: X.509 is ASN.1 data in DER encoding, which is nested tag-length-value triples.
 *
 * <pre>
 * Certificate     ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue BIT STRING }
 * TBSCertificate  ::= SEQUENCE { serialNumber INTEGER, signature AlgorithmIdentifier, issuer Name,
 *                                validity SEQUENCE { notBefore, notAfter }, subject Name,
 *                                subjectPublicKeyInfo }          (version 1: no version field, no extensions)
 * </pre>
 *
 * The result goes through the JDK's own X.509 parser and its signature is verified before it is
 * used, so a mistake here fails loudly instead of producing a broken keystore.
 */
final class SelfSignedCertificate {

    /** OBJECT IDENTIFIER 1.3.101.112 (Ed25519; the algorithm identifier has no parameters). */
    private static final byte[] ED25519_OID = {0x06, 0x03, 0x2B, 0x65, 0x70};
    /** OBJECT IDENTIFIER 2.5.4.3 (commonName). */
    private static final byte[] COMMON_NAME_OID = {0x06, 0x03, 0x55, 0x04, 0x03};

    private static final int INTEGER = 0x02;
    private static final int BIT_STRING = 0x03;
    private static final int UTF8_STRING = 0x0C;
    private static final int UTC_TIME = 0x17;
    private static final int GENERALIZED_TIME = 0x18;
    private static final int SEQUENCE = 0x30;
    private static final int SET = 0x31;

    private SelfSignedCertificate() {}

    static X509Certificate create(KeyPair keys, String commonName, Instant notBefore, Instant notAfter)
            throws GeneralSecurityException {
        byte[] algorithm = tlv(SEQUENCE, ED25519_OID);
        byte[] name = tlv(SEQUENCE, tlv(SET, tlv(SEQUENCE, COMMON_NAME_OID,
                tlv(UTF8_STRING, commonName.getBytes(StandardCharsets.UTF_8)))));
        byte[] serial = new BigInteger(127, new SecureRandom()).add(BigInteger.ONE).toByteArray(); // positive
        byte[] tbs = tlv(SEQUENCE,
                tlv(INTEGER, serial),
                algorithm,
                name,
                tlv(SEQUENCE, time(notBefore), time(notAfter)),
                name,                               // self-signed: the subject is its own issuer
                keys.getPublic().getEncoded());     // SubjectPublicKeyInfo, already DER-encoded by the JDK

        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate());
        signer.update(tbs);
        byte[] bitString = concat(new byte[] {0}, signer.sign()); // leading byte: no unused bits
        byte[] der = tlv(SEQUENCE, tbs, algorithm, tlv(BIT_STRING, bitString));

        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        certificate.verify(keys.getPublic());
        return certificate;
    }

    /** RFC 5280: UTCTime (two-digit year) up to 2049, GeneralizedTime from 2050. Whole seconds, in UTC. */
    private static byte[] time(Instant instant) {
        boolean utc = instant.atZone(ZoneOffset.UTC).getYear() < 2050;
        String pattern = utc ? "yyMMddHHmmss'Z'" : "yyyyMMddHHmmss'Z'";
        String text = DateTimeFormatter.ofPattern(pattern).withZone(ZoneOffset.UTC).format(instant);
        return tlv(utc ? UTC_TIME : GENERALIZED_TIME, text.getBytes(StandardCharsets.US_ASCII));
    }

    /** One DER element: tag, length (short form below 128, else long form), then the content. */
    static byte[] tlv(int tag, byte[]... parts) {
        byte[] content = concat(parts);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int length = content.length;
        if (length < 0x80) {
            out.write(length);
        } else {
            byte[] lengthBytes = BigInteger.valueOf(length).toByteArray();
            int skip = lengthBytes[0] == 0 ? 1 : 0; // no sign byte in DER lengths
            out.write(0x80 | (lengthBytes.length - skip));
            out.write(lengthBytes, skip, lengthBytes.length - skip);
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
