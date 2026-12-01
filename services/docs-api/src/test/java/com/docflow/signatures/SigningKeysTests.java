package com.docflow.signatures;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The keystore and the hand-written certificate in it (plain unit tests, no Spring). */
class SigningKeysTests {

    private static final byte[] DATA = "DocFlow signed decision v1\n".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path directory;

    @Test
    void theFirstStartCreatesAPasswordProtectedKeystoreAndLaterStartsReuseIt() throws Exception {
        Path file = directory.resolve("keys/signing-keys.p12");
        SigningKeys first = new SigningKeys(file, "secret-1", Clock.systemUTC());
        assertThat(file).exists();
        byte[] signature = first.sign(DATA);

        SigningKeys again = new SigningKeys(file, "secret-1", Clock.systemUTC());
        assertThat(again.currentKeyId()).isEqualTo(first.currentKeyId()).startsWith("ed25519-");
        assertThat(again.verify(first.currentKeyId(), DATA, signature)).as("same key after a restart").isTrue();
        assertThat(again.verify(first.currentKeyId(), "something else".getBytes(StandardCharsets.UTF_8), signature)).isFalse();
        assertThat(again.verify("ed25519-0000000000000000", DATA, signature)).as("unknown key").isFalse();

        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(file)) {
            store.load(in, "secret-1".toCharArray());
        }
        assertThat(store.isKeyEntry(first.currentKeyId())).isTrue();
    }

    @Test
    void theWrongPasswordOrNoPasswordIsRefused() {
        Path file = directory.resolve("signing-keys.p12");
        new SigningKeys(file, "right", Clock.systemUTC());
        assertThatThrownBy(() -> new SigningKeys(file, "wrong", Clock.systemUTC())).isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> new SigningKeys(directory.resolve("other.p12"), " ", Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("SIGNING_KEYSTORE_PASSWORD");
    }

    @Test
    void theSelfSignedCertificateIsValidX509() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Instant from = Instant.parse("2026-11-24T10:00:00Z");
        X509Certificate certificate = SelfSignedCertificate.create(keys, "DocFlow test key", from, Instant.parse("2126-11-24T10:00:00Z"));

        certificate.verify(keys.getPublic()); // signed by its own key
        certificate.checkValidity(java.util.Date.from(from.plusSeconds(60)));
        assertThat(certificate.getSubjectX500Principal().getName()).isEqualTo("CN=DocFlow test key");
        assertThat(certificate.getIssuerX500Principal()).isEqualTo(certificate.getSubjectX500Principal());
        assertThat(certificate.getNotAfter().toInstant()).as("GeneralizedTime after 2049").isEqualTo("2126-11-24T10:00:00Z");
        assertThat(certificate.getPublicKey()).isEqualTo(keys.getPublic());
        assertThat(certificate.getSigAlgName()).isEqualToIgnoringCase("Ed25519");
    }

    @Test
    void longDerLengthsUseTheLongForm() {
        byte[] content = new byte[300];
        byte[] element = SelfSignedCertificate.tlv(0x04, content);
        assertThat(element[0]).isEqualTo((byte) 0x04);
        assertThat(element[1]).as("two length bytes follow").isEqualTo((byte) 0x82);
        assertThat(((element[2] & 0xff) << 8) | (element[3] & 0xff)).isEqualTo(300);
        assertThat(SelfSignedCertificate.tlv(0x04, new byte[5])).startsWith(0x04, 5);
    }

    @Test
    void theCanonicalFormIsFixedAndRefusesLineBreaks() {
        SignedEntry entry = new SignedEntry("acme", 1, 2, 3, "a".repeat(64), 4, 5, 1, "APPROVED", "dora",
                Instant.parse("2026-11-24T09:13:08.095840Z"), null, SignedEntry.GENESIS);
        assertThat(entry.canonical()).isEqualTo("""
                DocFlow signed decision v1
                tenant: acme
                seq: 1
                document: 2
                version: 3
                version-sha256: %s
                review: 4
                task: 5
                step: 1
                decision: APPROVED
                signer: dora
                signed-at: 2026-11-24T09:13:08.095840Z
                comment-sha256: none
                previous-hash: %s
                """.formatted("a".repeat(64), "0".repeat(64)));
        assertThatThrownBy(() -> new SignedEntry("acme", 1, 2, 3, "a".repeat(64), 4, 5, 1, "APPROVED", "dora\nsigner: alice",
                Instant.EPOCH, null, SignedEntry.GENESIS)).isInstanceOf(IllegalArgumentException.class);
    }
}
