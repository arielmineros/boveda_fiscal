package bovedafiscal.api.almacen;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * Dónde se guardan los bytes. Fase 1: disco local; fase 3: S3 con Object Lock. La ruta lógica es la misma en las dos,
 * así que pasar a S3 es copiar y comparar hashes.
 */
public interface AlmacenDocumentos {

    /** El bucket, si las copias se identifican por su versión de S3; null en disco. */
    default String deposito() {
        return null;
    }

    /** Archivo vacío donde descargar antes de {@link #guardar}. */
    Path archivoTemporal() throws IOException;

    /**
     * Deja {@code contenido} como versión vigente de {@code ruta}. Si ahí había otro contenido, lo conserva como
     * versión anterior; si era el mismo, no cambia nada. Se puede repetir sin efectos. Consume {@code contenido}.
     *
     * @param sha256 del contenido, ya calculado al descargar
     */
    Guardado guardar(String ruta, Path contenido, String sha256) throws IOException;

    /** La ruta lógica de una versión ya no vigente de {@code ruta}. */
    String rutaDeVersion(String ruta, String sha256);

    /** El contenido más reciente de {@code ruta}. */
    InputStream abrir(String ruta) throws IOException;

    /**
     * Una versión concreta.
     *
     * @param versionId la que devolvió {@link #guardar}; en disco no se usa, porque cada versión tiene su ruta
     */
    InputStream abrir(String ruta, String versionId) throws IOException;

    /** Si está esa versión; en S3, sin versionId la respuesta es no: nunca se copió a este bucket. */
    boolean existe(String ruta, String versionId);

    /** Las rutas de lo guardado de un cliente. En S3, una por llave aunque tenga varias versiones. Hay que cerrar el Stream. */
    Stream<String> listar(String cliente) throws IOException;

    /** Dónde quedan los archivos de un cliente, para mostrarlo en la bitácora. */
    String ubicacion(String cliente);

    /** @param versionId la versión en S3; null en disco */
    record Guardado(String ruta, String versionId) {
    }
}
