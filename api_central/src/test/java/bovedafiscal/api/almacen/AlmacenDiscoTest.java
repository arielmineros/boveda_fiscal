package bovedafiscal.api.almacen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AlmacenDiscoTest {

    @TempDir
    Path raiz;

    @Test
    void guardaEnLaRutaLogicaYRepetirNoCambiaNada() throws IOException {
        AlmacenDisco almacen = new AlmacenDisco(raiz);
        String ruta = RutaLogica.de("ipcom", LocalDate.of(2026, 3, 9), "01", "ABC-123", Rol.DTE_PDF);
        assertThat(ruta).isEqualTo("ipcom/2026/03/01/ABC-123.pdf");

        almacen.guardar(ruta, temporal(almacen, "uno"), sha("uno"));
        almacen.guardar(ruta, temporal(almacen, "uno"), sha("uno"));

        assertThat(raiz.resolve(ruta)).hasContent("uno");
        assertThat(raiz.resolve("ipcom/2026/03/01/_versiones")).doesNotExist();
        assertThat(raiz.resolve(".tmp")).isEmptyDirectory();
    }

    @Test
    void unContenidoNuevoDejaElAnteriorEnVersiones() throws IOException {
        AlmacenDisco almacen = new AlmacenDisco(raiz);
        String ruta = "ipcom/2026/03/01/ABC-123.invalidacion.pdf";
        almacen.guardar(ruta, temporal(almacen, "uno"), sha("uno"));

        almacen.guardar(ruta, temporal(almacen, "dos"), sha("dos"));

        String anterior = almacen.rutaDeVersion(ruta, sha("uno"));
        assertThat(anterior).isEqualTo("ipcom/2026/03/01/_versiones/ABC-123.invalidacion." + sha("uno").substring(0, 16)
                + ".pdf");
        assertThat(raiz.resolve(ruta)).hasContent("dos");
        assertThat(raiz.resolve(anterior)).hasContent("uno");
    }

    @Test
    void siSeCortoEntreElDiscoYLaBaseRepetirDejaTodoEnOrden() throws IOException {
        AlmacenDisco almacen = new AlmacenDisco(raiz);
        String ruta = "ipcom/2026/03/01/X.pdf";
        almacen.guardar(ruta, temporal(almacen, "uno"), sha("uno"));
        // primera vez: el disco quedó con "dos" pero la base nunca se enteró
        almacen.guardar(ruta, temporal(almacen, "dos"), sha("dos"));

        // la corrida siguiente lo vuelve a bajar y lo guarda otra vez
        almacen.guardar(ruta, temporal(almacen, "dos"), sha("dos"));

        assertThat(raiz.resolve(ruta)).hasContent("dos");
        assertThat(raiz.resolve(almacen.rutaDeVersion(ruta, sha("uno")))).hasContent("uno");
        assertThat(raiz.resolve(almacen.rutaDeVersion(ruta, sha("dos")))).doesNotExist();
    }

    @Test
    void noSeSaleDeLaRaizYLimpiaTemporalesViejos() throws IOException {
        Files.createDirectories(raiz.resolve(".tmp"));
        Files.writeString(raiz.resolve(".tmp/descarga-vieja.tmp"), "resto");
        AlmacenDisco almacen = new AlmacenDisco(raiz);

        assertThat(raiz.resolve(".tmp")).isEmptyDirectory();
        assertThatThrownBy(() -> almacen.existe("../fuera.pdf", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> almacen.existe(".tmp/x", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RutaLogica.de("../x", null, null, "A", Rol.DTE_JSON))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(RutaLogica.de("ipcom", null, "../01", "A/../B", Rol.DTE_JSON)).isEqualTo("ipcom/0000/00/___01/A____B.json");
    }

    private static Path temporal(AlmacenDisco almacen, String texto) throws IOException {
        Path archivo = almacen.archivoTemporal();
        Files.writeString(archivo, texto);
        return archivo;
    }

    private static String sha(String texto) throws IOException {
        return Hashes.sha256(new ByteArrayInputStream(texto.getBytes(StandardCharsets.UTF_8)));
    }
}
