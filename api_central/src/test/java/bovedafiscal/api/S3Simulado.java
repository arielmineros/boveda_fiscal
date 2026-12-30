package bovedafiscal.api;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;

/** moto en modo servidor, con versionado y Object Lock. No comprueba permisos ni política del bucket. */
final class S3Simulado {

    static final GenericContainer<?> MOTO = new GenericContainer<>(DockerImageName.parse(
            "motoserver/moto@sha256:9d6a02f85c40484818cece7a5f54cb27ca4a5eabcfe395c8da1462dcd4997219"))
            .withExposedPorts(5000);

    static {
        // las que toma la API de la cadena de credenciales; el simulador acepta cualquiera
        System.setProperty("aws.accessKeyId", "prueba");
        System.setProperty("aws.secretAccessKey", "prueba");
        MOTO.start();
    }

    private S3Simulado() {
    }

    static String url() {
        return "http://127.0.0.1:" + MOTO.getMappedPort(5000);
    }

    static S3Client cliente(String url) {
        return S3Client.builder().region(Region.US_EAST_1).endpointOverride(URI.create(url)).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("prueba", "prueba")))
                .build();
    }

    static void vaciar() throws IOException {
        try {
            HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url() + "/moto-api/reset"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static void crearBucket(S3Client s3, String bucket, ObjectLockRetentionMode modo, Integer dias, Integer anios) {
        s3.createBucket(b -> b.bucket(bucket).objectLockEnabledForBucket(true));
        s3.putObjectLockConfiguration(b -> b.bucket(bucket).objectLockConfiguration(c -> c
                .objectLockEnabled(ObjectLockEnabled.ENABLED)
                .rule(r -> r.defaultRetention(d -> d.mode(modo).days(dias).years(anios)))));
    }
}
