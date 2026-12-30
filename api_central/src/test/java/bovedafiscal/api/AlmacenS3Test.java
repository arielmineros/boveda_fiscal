package bovedafiscal.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import bovedafiscal.api.almacen.AlmacenDocumentos.Guardado;
import bovedafiscal.api.almacen.AlmacenS3;
import bovedafiscal.api.almacen.Hashes;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ObjectLockMode;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** El almacén de S3 por sí solo, contra el S3 simulado. */
class AlmacenS3Test {

    static final String BUCKET = "boveda-almacen";
    static final String RUTA = "prueba/2026/11/01/ABC-1.pdf";
    static final S3Client S3 = S3Simulado.cliente(S3Simulado.url());

    final AlmacenS3 almacen = new AlmacenS3(S3, BUCKET);

    @BeforeEach
    void limpiar() throws IOException {
        S3Simulado.vaciar();
        S3Simulado.crearBucket(S3, BUCKET, ObjectLockRetentionMode.GOVERNANCE, 1, null);
    }

    @Test
    void cadaObjetoQuedaBloqueadoConSusMetadatosYNoSePuedeBorrar() throws IOException {
        Guardado guardado = guardar(almacen, RUTA, "%PDF-uno".getBytes());

        HeadObjectResponse cabecera = S3.headObject(b -> b.bucket(BUCKET).key(RUTA));
        assertThat(cabecera.versionId()).isEqualTo(guardado.versionId());
        assertThat(cabecera.objectLockMode()).isEqualTo(ObjectLockMode.GOVERNANCE);
        assertThat(cabecera.objectLockRetainUntilDate())
                .isBetween(Instant.now().plus(Duration.ofHours(23)), Instant.now().plus(Duration.ofHours(25)));
        assertThat(cabecera.contentType()).isEqualTo("application/pdf");
        assertThat(cabecera.metadata()).containsEntry("cliente", "prueba").containsEntry("codigo-generacion", "ABC-1")
                .containsEntry("sha256", sha("%PDF-uno".getBytes()));
        assertThatThrownBy(() -> S3.deleteObject(b -> b.bucket(BUCKET).key(RUTA).versionId(guardado.versionId())))
                .isInstanceOf(S3Exception.class);
        assertThat(almacen.existe(RUTA, guardado.versionId())).isTrue();
    }

    @Test
    void unContenidoNuevoCreaVersionYElMismoNo() throws IOException {
        Guardado uno = guardar(almacen, RUTA, "%PDF-uno".getBytes());
        assertThat(guardar(almacen, RUTA, "%PDF-uno".getBytes())).isEqualTo(uno);
        Guardado dos = guardar(almacen, RUTA, "%PDF-dos".getBytes());

        assertThat(dos.versionId()).isNotEqualTo(uno.versionId());
        assertThat(S3.listObjectVersions(b -> b.bucket(BUCKET)).versions()).hasSize(2);
        String anterior = almacen.rutaDeVersion(RUTA, sha("%PDF-uno".getBytes()));
        assertThat(anterior).startsWith("prueba/2026/11/01/_versiones/ABC-1.");
        assertThat(leer(almacen, anterior, uno.versionId())).isEqualTo("%PDF-uno".getBytes());
        assertThat(leer(almacen, RUTA, dos.versionId())).isEqualTo("%PDF-dos".getBytes());
        assertThat(almacen.existe(RUTA, null)).isFalse();
        assertThat(almacen.existe("prueba/2026/11/01/NO.pdf", uno.versionId())).isFalse();
    }

    @Test
    void unArchivoGrandeSubeCompleto() throws IOException {
        byte[] grande = new byte[20 * 1024 * 1024];
        new Random(1).nextBytes(grande);
        Guardado guardado = guardar(almacen, RUTA, grande);
        assertThat(sha(leer(almacen, RUTA, guardado.versionId()))).isEqualTo(sha(grande));
    }

    @Test
    void soloAceptaElBucketEsperado() {
        assertThat(almacen.comprobar("GOVERNANCE")).isEqualTo("GOVERNANCE, 1 días");
        assertThatThrownBy(() -> almacen.comprobar("COMPLIANCE")).hasMessageContaining("¿es el bucket correcto?");
        S3Simulado.crearBucket(S3, "un-anio", ObjectLockRetentionMode.COMPLIANCE, null, 1);
        assertThatThrownBy(() -> new AlmacenS3(S3, "un-anio").comprobar("COMPLIANCE"))
                .hasMessageContaining("menos de 10 años");
        S3Simulado.crearBucket(S3, "definitivo", ObjectLockRetentionMode.COMPLIANCE, null, 10);
        assertThat(new AlmacenS3(S3, "definitivo").comprobar("COMPLIANCE")).isEqualTo("COMPLIANCE, 10 años");
        S3.createBucket(b -> b.bucket("sin-candado"));
        assertThatThrownBy(() -> new AlmacenS3(S3, "sin-candado").comprobar("GOVERNANCE"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AlmacenS3(S3, "no-existe").comprobar("GOVERNANCE"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void unCorteDeRedAMitadDeLaSubidaSeReintentaSinDejarNadaAMedias() throws IOException {
        byte[] contenido = new byte[3 * 1024 * 1024];
        new Random(2).nextBytes(contenido);
        try (RedQueCorta red = new RedQueCorta(1024 * 1024)) {
            Guardado guardado = guardar(new AlmacenS3(S3Simulado.cliente(red.url()), BUCKET), RUTA, contenido);

            assertThat(red.cortes.get()).isEqualTo(1);
            assertThat(S3.listObjectVersions(b -> b.bucket(BUCKET)).versions()).hasSize(1);
            assertThat(sha(leer(almacen, RUTA, guardado.versionId()))).isEqualTo(sha(contenido));
        }
    }

    /** Reenvía a moto, pero la primera vez que pasan {@code limite} bytes por una conexión, la corta. */
    private static final class RedQueCorta implements AutoCloseable {
        final ServerSocket servidor = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final AtomicInteger cortes = new AtomicInteger();

        RedQueCorta(long limite) throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!servidor.isClosed()) {
                    try {
                        Socket entra = servidor.accept();
                        Socket sale = new Socket("127.0.0.1", S3Simulado.MOTO.getMappedPort(5000));
                        Thread.ofVirtual().start(() -> pasar(entra, sale, limite));
                        Thread.ofVirtual().start(() -> pasar(sale, entra, Long.MAX_VALUE));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        String url() {
            return "http://127.0.0.1:" + servidor.getLocalPort();
        }

        private void pasar(Socket de, Socket a, long limite) {
            try (de; a) {
                byte[] bufer = new byte[16 * 1024];
                long total = 0;
                for (int n; (n = de.getInputStream().read(bufer)) > 0; ) {
                    total += n;
                    if (total > limite && cortes.compareAndSet(0, 1)) {
                        return;
                    }
                    a.getOutputStream().write(bufer, 0, n);
                }
            } catch (IOException e) {
                // la otra punta cerró
            }
        }

        @Override
        public void close() throws IOException {
            servidor.close();
        }
    }

    private static Guardado guardar(AlmacenS3 almacen, String ruta, byte[] contenido) throws IOException {
        Path temporal = almacen.archivoTemporal();
        Files.write(temporal, contenido);
        Guardado guardado = almacen.guardar(ruta, temporal, sha(contenido));
        assertThat(temporal).doesNotExist();
        return guardado;
    }

    private static byte[] leer(AlmacenS3 almacen, String ruta, String versionId) throws IOException {
        try (InputStream contenido = almacen.abrir(ruta, versionId)) {
            return contenido.readAllBytes();
        }
    }

    private static String sha(byte[] contenido) throws IOException {
        return Hashes.sha256(new java.io.ByteArrayInputStream(contenido));
    }
}
