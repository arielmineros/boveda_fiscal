package bovedafiscal.api.almacen;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * El almacén de la fase 1. La versión vigente queda en la ruta lógica; cuando llega otra, la anterior se copia
 * primero a {@code _versiones/codigo.<sha256 corto>.ext} y solo entonces se reemplaza. El nombre de la copia sale
 * del contenido real del archivo, no del índice, así que si una corrida se corta entre el disco y la base, la
 * siguiente deja todo en orden.
 */
public class AlmacenDisco implements AlmacenDocumentos {

    private static final String TEMPORALES = ".tmp";

    private final Path raiz;
    private final Path temporales;

    public AlmacenDisco(Path raiz) {
        this.raiz = raiz.toAbsolutePath().normalize();
        this.temporales = this.raiz.resolve(TEMPORALES);
        try {
            Files.createDirectories(temporales);
            // lo que quedó de una corrida cortada: nunca llegó a guardarse
            try (Stream<Path> restos = Files.list(temporales)) {
                for (Path resto : restos.toList()) {
                    Files.deleteIfExists(resto);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo preparar el almacén en " + this.raiz, e);
        }
    }

    public Path raiz() {
        return raiz;
    }

    @Override
    public Path archivoTemporal() throws IOException {
        // en la misma partición que el destino, para que el movimiento final sea atómico
        return Files.createTempFile(temporales, "descarga-", ".tmp");
    }

    @Override
    public Guardado guardar(String ruta, Path contenido, String sha256) throws IOException {
        Path destino = resolver(ruta);
        try {
            Files.createDirectories(destino.getParent());
            if (Files.exists(destino)) {
                String actual = Hashes.sha256(destino);
                if (actual.equals(sha256)) {
                    return new Guardado(ruta, null);
                }
                Path anterior = resolver(rutaDeVersion(ruta, actual));
                if (!Files.exists(anterior)) {
                    Files.createDirectories(anterior.getParent());
                    Path copia = archivoTemporal();
                    Files.copy(destino, copia, REPLACE_EXISTING);
                    asegurarEnDisco(copia);
                    Files.move(copia, anterior, ATOMIC_MOVE);
                }
            }
            asegurarEnDisco(contenido);
            Files.move(contenido, destino, ATOMIC_MOVE, REPLACE_EXISTING);
            return new Guardado(ruta, null);
        } finally {
            Files.deleteIfExists(contenido);
        }
    }

    @Override
    public String rutaDeVersion(String ruta, String sha256) {
        return RutaLogica.deVersion(ruta, sha256);
    }

    @Override
    public InputStream abrir(String ruta) throws IOException {
        return Files.newInputStream(resolver(ruta));
    }

    @Override
    public InputStream abrir(String ruta, String versionId) throws IOException {
        return abrir(ruta);
    }

    @Override
    public boolean existe(String ruta, String versionId) {
        return Files.isRegularFile(resolver(ruta));
    }

    @Override
    public Stream<String> listar(String cliente) throws IOException {
        Path carpeta = resolver(cliente);
        if (!Files.isDirectory(carpeta)) {
            return Stream.empty();
        }
        return Files.walk(carpeta).filter(Files::isRegularFile)
                .map(archivo -> raiz.relativize(archivo).toString().replace('\\', '/'));
    }

    @Override
    public String ubicacion(String cliente) {
        return raiz.resolve(cliente).toString();
    }

    private Path resolver(String ruta) {
        Path archivo = raiz.resolve(ruta).normalize();
        if (!archivo.startsWith(raiz) || archivo.equals(raiz) || archivo.startsWith(temporales)) {
            throw new IllegalArgumentException("ruta fuera del almacén: " + ruta);
        }
        return archivo;
    }

    private static void asegurarEnDisco(Path archivo) throws IOException {
        try (FileChannel canal = FileChannel.open(archivo, WRITE)) {
            canal.force(true);
        }
    }
}
