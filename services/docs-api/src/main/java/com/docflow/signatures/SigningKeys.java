package com.docflow.signatures;

import com.docflow.shared.DocflowProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The server's signing keys, in a password-protected PKCS#12 keystore on the API's own volume.
 *
 * <ul>
 *   <li><b>First start</b>: no keystore yet, so one is created with a new Ed25519 key pair (and the
 *       self-signed certificate PKCS#12 requires, see {@link SelfSignedCertificate}).</li>
 *   <li><b>Signing</b> uses the newest key. Each signature records its key's id (the keystore alias),
 *       so older keys keep verifying their own signatures after a new key is added.</li>
 *   <li><b>Verification trusts only this keystore.</b> The database holds signatures and key ids,
 *       never the keys: someone able to write to Postgres can't swap in a key of their own and
 *       re-sign history.</li>
 *   <li>The key id is derived from the public key ({@code ed25519-} + the first 16 hex digits of the
 *       SHA-256 of its encoding), so anyone holding the public key can check it matches the id.</li>
 * </ul>
 *
 * The password comes from {@code SIGNING_KEYSTORE_PASSWORD} in .env. Without one, the API refuses
 * to start: an unprotected signing key would make the signatures worthless.
 */
@Component
public class SigningKeys {

    private static final Logger log = LoggerFactory.getLogger(SigningKeys.class);
    static final String ALGORITHM = "Ed25519";

    /** A key the keystore holds: its id, public key, and when it was created. */
    public record KeyInfo(String keyId, String algorithm, PublicKey publicKey, Instant createdAt, boolean current) {

        /** The public key as PEM text: what someone verifying signatures elsewhere needs. */
        public String publicKeyPem() {
            String base64 = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(publicKey.getEncoded());
            return "-----BEGIN PUBLIC KEY-----\n" + base64 + "\n-----END PUBLIC KEY-----\n";
        }
    }

    private record Entry(KeyInfo info, PrivateKey privateKey) {}

    private final Map<String, Entry> keys;
    private final Entry current;

    @Autowired
    SigningKeys(DocflowProperties props, Clock clock) {
        this(props.signatures().keystorePath(), props.signatures().keystorePassword(), clock);
    }

    SigningKeys(Path keystore, String password, Clock clock) {
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("docflow.signatures.keystore-password is empty: set SIGNING_KEYSTORE_PASSWORD "
                    + "(run scripts/init-env.ps1). Signing keys are never stored unprotected.");
        }
        char[] secret = password.toCharArray();
        try {
            if (!Files.exists(keystore)) {
                create(keystore, secret, clock.instant());
            }
            List<Entry> loaded = load(keystore, secret);
            if (loaded.isEmpty()) {
                throw new IllegalStateException("The keystore " + keystore + " holds no signing key");
            }
            Entry newest = Collections.max(loaded, Comparator.comparing(entry -> entry.info().createdAt()));
            List<Entry> marked = new ArrayList<>();
            for (Entry entry : loaded) {
                KeyInfo info = entry.info();
                marked.add(new Entry(new KeyInfo(info.keyId(), info.algorithm(), info.publicKey(), info.createdAt(),
                        entry == newest), entry.privateKey()));
            }
            this.keys = marked.stream().collect(Collectors.toUnmodifiableMap(entry -> entry.info().keyId(), Function.identity()));
            this.current = keys.get(newest.info().keyId());
        } catch (IOException e) {
            throw new UncheckedIOException("Can't read the signing keystore " + keystore
                    + " (wrong SIGNING_KEYSTORE_PASSWORD, or a damaged file?)", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The signing keystore " + keystore + " is unusable", e);
        }
        log.info("Signing with key {} ({} key(s) in {})", current.info().keyId(), keys.size(), keystore);
    }

    /** The key new signatures are made with. */
    public String currentKeyId() {
        return current.info().keyId();
    }

    /** Every key, newest first: the public halves, for anyone who wants to verify. */
    public List<KeyInfo> publicKeys() {
        return keys.values().stream().map(Entry::info)
                .sorted(Comparator.comparing(KeyInfo::createdAt).reversed()).toList();
    }

    /** Signs with the current key. */
    byte[] sign(byte[] data) {
        try {
            Signature signer = Signature.getInstance(ALGORITHM);
            signer.initSign(current.privateKey());
            signer.update(data);
            return signer.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Signing failed", e);
        }
    }

    /** Whether {@code keyId} is one of our keys. */
    boolean knows(String keyId) {
        return keys.containsKey(keyId);
    }

    /** Checks a signature made by key {@code keyId}; false for a wrong signature or an unknown key. */
    boolean verify(String keyId, byte[] data, byte[] signature) {
        Entry entry = keys.get(keyId);
        if (entry == null) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(entry.info().publicKey());
            verifier.update(data);
            return verifier.verify(signature);
        } catch (GeneralSecurityException e) {
            return false; // e.g. a signature of the wrong length: not valid, whatever the reason
        }
    }

    static String keyIdOf(PublicKey publicKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(publicKey.getEncoded());
            return "ed25519-" + HexFormat.of().formatHex(digest, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A new keystore with one new key, written to a temporary file and then moved in place. */
    private static void create(Path keystore, char[] password, Instant now) throws IOException, GeneralSecurityException {
        KeyPair pair = KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
        String keyId = keyIdOf(pair.getPublic());
        X509Certificate certificate = SelfSignedCertificate.create(pair, "DocFlow signing key " + keyId,
                now.truncatedTo(ChronoUnit.SECONDS), now.plus(36_500, ChronoUnit.DAYS));
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry(keyId, pair.getPrivate(), password, new Certificate[] {certificate});
        Path directory = keystore.toAbsolutePath().getParent();
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, "signing-keys", ".tmp");
        try (OutputStream out = Files.newOutputStream(temporary)) {
            store.store(out, password);
        }
        Files.move(temporary, keystore, StandardCopyOption.ATOMIC_MOVE);
        log.info("Created the signing keystore {} with key {}", keystore, keyId);
    }

    private static List<Entry> load(Path keystore, char[] password) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, password);
        }
        List<Entry> entries = new ArrayList<>();
        for (String alias : Collections.list(store.aliases())) {
            if (!store.isKeyEntry(alias)) {
                continue;
            }
            X509Certificate certificate = (X509Certificate) store.getCertificate(alias);
            PrivateKey privateKey = (PrivateKey) store.getKey(alias, password);
            entries.add(new Entry(new KeyInfo(alias, ALGORITHM, certificate.getPublicKey(),
                    certificate.getNotBefore().toInstant(), false), privateKey));
        }
        return entries;
    }
}
