package com.docflow.storage;

import com.docflow.shared.DocflowProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

/**
 * The object store, seen through the S3 API (SeaweedFS here; AWS S3, Garage or MinIO would do).
 *
 * <p>Key layout, all in one bucket, one prefix per tenant:
 * <pre>
 * {tenant}/blobs/{sha256}      file contents, named by their own hash (content-addressed, immutable)
 * {tenant}/staging/{uploadId}  where a browser uploads to; checked, then copied to blobs/ and deleted
 * </pre>
 *
 * <p>File bytes never pass through the API on their way in or out: browsers PUT to and GET from
 * short-lived presigned URLs. The API only reads a file back once, to recompute its SHA-256 before
 * accepting it as a version.
 */
@Component
public class BlobStorage {

    /**
     * A presigned request: the URL, plus headers the caller must send exactly as given (they are
     * part of the signature).
     */
    public record SignedRequest(URI url, Map<String, String> headers, Instant expiresAt) {

        public SignedRequest {
            headers = Map.copyOf(headers);
        }
    }

    private final S3Client s3;
    private final S3Presigner presigner;
    private final String bucket;

    BlobStorage(S3Client s3, S3Presigner presigner, DocflowProperties props) {
        this.s3 = s3;
        this.presigner = presigner;
        this.bucket = props.storage().bucket();
    }

    public static String blobKey(String tenantId, String sha256) {
        return tenantId + "/blobs/" + sha256;
    }

    public static String stagingKey(String tenantId, UUID uploadId) {
        return tenantId + "/staging/" + uploadId;
    }

    /**
     * A URL to PUT exactly one file to {@code key}. The declared SHA-256 is part of the signature
     * ({@code x-amz-checksum-sha256}), so the store itself refuses a body with any other content.
     * The API still recomputes the hash afterwards ({@link #sha256Hex}): it doesn't rely on any one
     * component to have checked.
     */
    public SignedRequest signUpload(String key, String sha256Hex, Duration ttl) {
        String checksum = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha256Hex));
        PutObjectRequest put = PutObjectRequest.builder().bucket(bucket).key(key).checksumSHA256(checksum).build();
        PresignedPutObjectRequest presigned = presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .putObjectRequest(put)
                .build());
        Map<String, String> headers = new LinkedHashMap<>();
        presigned.signedHeaders().forEach((name, values) -> {
            if (!"host".equalsIgnoreCase(name)) { // the HTTP client sets Host from the URL itself
                headers.put(name, String.join(",", values));
            }
        });
        return new SignedRequest(toUri(presigned.url()), headers, presigned.expiration());
    }

    /**
     * A URL to GET the file at {@code key}, delivered as a download named {@code fileName}. The
     * store sets Content-Disposition (attachment) and Content-Type from the signed query, because one
     * content-addressed blob can be several documents with different names.
     */
    public SignedRequest signDownload(String key, String fileName, String contentType, Duration ttl) {
        String disposition = ContentDisposition.attachment().filename(fileName, StandardCharsets.UTF_8).build().toString();
        GetObjectRequest get = GetObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .responseContentDisposition(disposition)
                .responseContentType(contentType)
                .build();
        var presigned = presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .getObjectRequest(get)
                .build());
        return new SignedRequest(toUri(presigned.url()), Map.of(), presigned.expiration());
    }

    /** The object's size, or empty if there is no such object. */
    public OptionalLong size(String key) {
        try {
            return OptionalLong.of(s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()).contentLength());
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return OptionalLong.empty();
            }
            throw e;
        }
    }

    public boolean exists(String key) {
        return size(key).isPresent();
    }

    /**
     * The object's bytes, streamed from the store (for text extraction: they go straight on to Tika,
     * never into memory as a whole). The caller must close the stream.
     *
     * @throws S3Exception with status 404 if there is no such object
     */
    public InputStream read(String key) {
        return s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build());
    }

    /** Reads the whole object and returns the SHA-256 of what is actually stored, in lowercase hex. */
    public String sha256Hex(String key) {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build())) {
            for (int read = in.read(buffer); read != -1; read = in.read(buffer)) {
                digest.update(buffer, 0, read);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Reading " + key + " failed", e);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Server-side copy: the bytes stay inside the store. */
    public void copy(String fromKey, String toKey) {
        s3.copyObject(CopyObjectRequest.builder()
                .sourceBucket(bucket).sourceKey(fromKey)
                .destinationBucket(bucket).destinationKey(toKey)
                .build());
    }

    /** Deletes the object; deleting one that doesn't exist is not an error (S3 semantics). */
    public void delete(String key) {
        s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
    }

    /** For tests and the demo: stores bytes directly (the app itself never uploads through the API). */
    public void put(String key, byte[] content) {
        s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).build(), RequestBody.fromBytes(content));
    }

    /** Creates the bucket if it doesn't exist yet (first start). */
    void ensureBucket() {
        try {
            s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
        } catch (S3Exception e) {
            if (e.statusCode() != 404) {
                throw e;
            }
            s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        }
    }

    String bucket() {
        return bucket;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }

    private static URI toUri(java.net.URL url) {
        try {
            return url.toURI();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Presigner produced an invalid URL", e);
        }
    }
}
