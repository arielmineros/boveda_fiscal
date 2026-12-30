package bovedafiscal.api.almacen;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.DefaultRetention;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ObjectLockConfiguration;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * El almacén de la fase 3: un bucket con versiones y Object Lock. La llave es la ruta lógica y todas las versiones de
 * un archivo comparten llave: la anterior no se mueve a {@code _versiones/}, se distingue por su versionId. En el
 * índice conserva la misma ruta lógica que en disco.
 *
 * <p>La retención la pone el bucket. Aquí nunca se borra ni se cambia una retención, y la API no necesita permiso
 * para hacerlo. Cada archivo sube en una sola petición con su SHA-256, que S3 comprueba antes de aceptarlo.
 */
public class AlmacenS3 implements AlmacenDocumentos {

    static final int ANIOS_COMPLIANCE = 10;
    private static final String SHA256 = "sha256";
    private static final Pattern VERSION = Pattern.compile("(.*/)_versiones/(.+)\\.[0-9a-f]{16}(\\.[^./]+)");

    private final S3Client s3;
    private final String bucket;

    public AlmacenS3(S3Client s3, String bucket) {
        this.s3 = s3;
        this.bucket = bucket;
    }

    /**
     * Comprueba que el bucket es el que se espera, antes de subir nada: en COMPLIANCE un error no se puede borrar.
     *
     * @param retencion GOVERNANCE (pruebas) o COMPLIANCE (el definitivo, de 10 años como mínimo)
     * @return la retención, para la bitácora
     */
    public String comprobar(String retencion) {
        try {
            if (s3.getBucketVersioning(b -> b.bucket(bucket)).status() != BucketVersioningStatus.ENABLED) {
                throw new IllegalStateException("El bucket " + bucket + " no tiene activado el versionado");
            }
            ObjectLockConfiguration candado = s3.getObjectLockConfiguration(b -> b.bucket(bucket))
                    .objectLockConfiguration();
            DefaultRetention regla = candado == null || candado.objectLockEnabled() != ObjectLockEnabled.ENABLED
                    || candado.rule() == null ? null : candado.rule().defaultRetention();
            if (regla == null) {
                throw new IllegalStateException("El bucket " + bucket + " no tiene Object Lock con retención por defecto");
            }
            if (!regla.modeAsString().equals(retencion)) {
                throw new IllegalStateException("El bucket " + bucket + " está en " + regla.modeAsString()
                        + " y la configuración espera " + retencion + ": ¿es el bucket correcto?");
            }
            int anios = regla.years() == null ? 0 : regla.years();
            int dias = regla.days() == null ? 0 : regla.days();
            if (regla.mode() == ObjectLockRetentionMode.COMPLIANCE && anios < ANIOS_COMPLIANCE
                    && dias < ANIOS_COMPLIANCE * 365) {
                throw new IllegalStateException("El bucket " + bucket + " está en COMPLIANCE con menos de "
                        + ANIOS_COMPLIANCE + " años de retención");
            }
            return regla.modeAsString() + ", " + (anios > 0 ? anios + " años" : dias + " días");
        } catch (SdkException e) {
            throw new IllegalStateException("No se pudo revisar el bucket " + bucket + ": " + e.getMessage(), e);
        }
    }

    @Override
    public String deposito() {
        return bucket;
    }

    @Override
    public Path archivoTemporal() throws IOException {
        return Files.createTempFile("boveda-", ".tmp");
    }

    @Override
    public Guardado guardar(String ruta, Path contenido, String sha256) throws IOException {
        String llave = llave(ruta);
        try {
            HeadObjectResponse actual = cabecera(llave, null);
            if (actual != null && sha256.equals(actual.metadata().get(SHA256))) {
                // ya se subió: por ejemplo, la corrida se cortó antes de anotarlo en el índice
                return new Guardado(ruta, actual.versionId());
            }
            PutObjectResponse subido = s3.putObject(b -> b.bucket(bucket).key(llave)
                    .contentType(llave.endsWith(".pdf") ? "application/pdf" : "application/json")
                    // con Object Lock, S3 exige declarar también el algoritmo
                    .checksumAlgorithm(ChecksumAlgorithm.SHA256)
                    .checksumSHA256(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha256)))
                    .metadata(metadatos(llave, sha256)), RequestBody.fromFile(contenido));
            if (subido.versionId() == null) {
                throw new IOException("S3 no devolvió la versión de " + llave + ": ¿el bucket tiene versionado?");
            }
            return new Guardado(ruta, subido.versionId());
        } catch (SdkException e) {
            throw new IOException("No se pudo guardar " + llave + " en S3: " + e.getMessage(), e);
        } finally {
            Files.deleteIfExists(contenido);
        }
    }

    /** La misma ruta lógica que en disco, para que el índice sirva con los dos; ver {@link #llave}. */
    @Override
    public String rutaDeVersion(String ruta, String sha256) {
        return RutaLogica.deVersion(ruta, sha256);
    }

    @Override
    public InputStream abrir(String ruta) throws IOException {
        return abrirVersion(ruta, null);
    }

    @Override
    public InputStream abrir(String ruta, String versionId) throws IOException {
        if (versionId == null) {
            throw new FileNotFoundException(ruta + " no se ha copiado al bucket " + bucket);
        }
        return abrirVersion(ruta, versionId);
    }

    private InputStream abrirVersion(String ruta, String versionId) throws IOException {
        try {
            return s3.getObject(b -> b.bucket(bucket).key(llave(ruta)).versionId(versionId));
        } catch (SdkException e) {
            throw new IOException("No se pudo leer " + ruta + " de S3: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean existe(String ruta, String versionId) {
        try {
            return versionId != null && cabecera(llave(ruta), versionId) != null;
        } catch (SdkException e) {
            // sin permiso o sin red no se sabe si está: no se puede reportar como ausente
            throw new UncheckedIOException(new IOException("No se pudo consultar " + ruta + " en S3: "
                    + e.getMessage(), e));
        }
    }

    /** Una vez cada llave, aunque tenga varias versiones. */
    @Override
    public Stream<String> listar(String cliente) {
        return s3.listObjectsV2Paginator(b -> b.bucket(bucket).prefix(cliente + "/")).contents().stream()
                .map(S3Object::key);
    }

    @Override
    public String ubicacion(String cliente) {
        return "s3://" + bucket + "/" + cliente;
    }

    /** null si no existe. */
    private HeadObjectResponse cabecera(String llave, String versionId) {
        try {
            return s3.headObject(b -> b.bucket(bucket).key(llave).versionId(versionId));
        } catch (S3Exception e) {
            // 404; o 400 si el versionId no tiene la forma de los de este bucket
            if (e.statusCode() == 404 || versionId != null && e.statusCode() == 400) {
                return null;
            }
            throw e;
        }
    }

    private static Map<String, String> metadatos(String llave, String sha256) {
        String nombre = llave.substring(llave.lastIndexOf('/') + 1);
        return Map.of(SHA256, sha256, "cliente", llave.substring(0, llave.indexOf('/')),
                "codigo-generacion", nombre.substring(0, nombre.indexOf('.')));
    }

    /** {@code c/2026/11/01/_versiones/X.<sha>.pdf} -> {@code c/2026/11/01/X.pdf}. */
    static String llave(String ruta) {
        Matcher version = VERSION.matcher(ruta);
        return version.matches() ? version.group(1) + version.group(2) + version.group(3) : ruta;
    }
}
