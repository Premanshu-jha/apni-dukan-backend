package in.apnidukan.files.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.net.URI;
import java.time.Duration;
import java.util.stream.Stream;

/**
 * The public bucket (PUBLIC_PHOTOS_*): anyone can open what is in it, so it is never the bucket with the licences and the
 * owners' photos (refused at the start), and its access key should open nothing else. Off until all four settings are there.
 */
@Component
public final class PublicPhotoBucket implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(PublicPhotoBucket.class);

    /**
     * A deleted photo is gone everywhere within this time: Cloudflare and browsers keep a copy no longer (the rest of the
     * page is as old at most).
     */
    static final String CACHE_CONTROL = "public, max-age=300";

    private final S3Client s3;
    private final String bucket;
    private final String baseUrl;

    public PublicPhotoBucket(@Value("${app.public-photos.bucket:}") String bucket,
                             @Value("${app.public-photos.access-key:}") String accessKey,
                             @Value("${app.public-photos.secret-key:}") String secretKey,
                             @Value("${app.public-photos.base-url:}") String baseUrl,
                             @Value("${app.r2.bucket:}") String mainBucket,
                             @Value("${app.r2.endpoint:}") String endpoint,
                             @Value("${app.r2.region:auto}") String region,
                             @Value("${app.r2.attempt-timeout:5s}") Duration attemptTimeout,
                             @Value("${app.r2.call-timeout:15s}") Duration callTimeout) {
        this.bucket = bucket.strip();
        this.baseUrl = baseUrl.strip().replaceAll("/+$", "");
        if (!this.bucket.isEmpty() && this.bucket.equals(mainBucket.strip())) {
            throw new IllegalStateException("PUBLIC_PHOTOS_BUCKET is the same bucket as R2_BUCKET, which holds licences and "
                    + "owners' photos and must never be public. Make a bucket of its own for the public photos.");
        }
        long set = Stream.of(this.bucket, accessKey, secretKey, this.baseUrl).filter(v -> !v.isBlank()).count();
        if (set > 0 && set < 4) {
            log.warn("Public photos are off: set all of PUBLIC_PHOTOS_BUCKET, PUBLIC_PHOTOS_ACCESS_KEY, "
                    + "PUBLIC_PHOTOS_SECRET_KEY and PUBLIC_PHOTOS_BASE_URL (only {} of 4 are there)", set);
        }
        this.s3 = set < 4 ? null : S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKey.strip(), secretKey.strip())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(c -> c.apiCallAttemptTimeout(attemptTimeout).apiCallTimeout(callTimeout))
                .build();
    }

    public boolean on() {
        return s3 != null;
    }

    public String url(String key) {
        return baseUrl + "/" + key;
    }

    public void put(String key, byte[] jpeg) {
        client().putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType("image/jpeg")
                .cacheControl(CACHE_CONTROL).build(), RequestBody.fromBytes(jpeg));
    }

    public void delete(String key) {
        client().deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
    }

    private S3Client client() {
        if (s3 == null) {
            throw new IllegalStateException("The public photo store isn't set up");
        }
        return s3;
    }

    @Override
    public void destroy() {
        if (s3 != null) {
            s3.close();
        }
    }
}
