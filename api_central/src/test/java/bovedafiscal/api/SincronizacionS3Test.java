package bovedafiscal.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.sincronizacion.SincronizacionService.Solicitud;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.S3Object;

/** Fase 3A: las mismas pruebas de la fase 1 con los archivos en S3 (simulado), más las de copiar de disco a S3. */
class SincronizacionS3Test extends SincronizacionTest {

    static final String BUCKET = "boveda-prueba";
    static final S3Client S3 = S3Simulado.cliente(S3Simulado.url());

    @DynamicPropertySource
    static void s3(DynamicPropertyRegistry r) throws IOException {
        S3Simulado.vaciar();
        crear();
        r.add("boveda.almacen.tipo", () -> "s3");
        r.add("boveda.almacen.s3.bucket", () -> BUCKET);
        r.add("boveda.almacen.s3.retencion", () -> "GOVERNANCE");
        r.add("boveda.almacen.s3.endpoint", S3Simulado::url);
    }

    private static void crear() {
        S3Simulado.crearBucket(S3, BUCKET, ObjectLockRetentionMode.GOVERNANCE, 1, null);
    }

    @Override
    void vaciarAlmacen() throws IOException {
        S3Simulado.vaciar();
        crear();
    }

    @Override
    byte[] leer(String ruta) {
        String version = db.sql("""
                SELECT c.version_id FROM copia_s3 c JOIN archivo a ON a.id = c.archivo_id
                 WHERE a.ruta = ? AND c.bucket = ?""").params(ruta, BUCKET).query(String.class).single();
        return S3.getObjectAsBytes(b -> b.bucket(BUCKET).key(llave(ruta)).versionId(version)).asByteArray();
    }

    /** Solo un administrador puede: el bucket de prueba está en GOVERNANCE. */
    @Override
    void borrar(String ruta) {
        String version = S3.headObject(b -> b.bucket(BUCKET).key(ruta)).versionId();
        S3.deleteObject(b -> b.bucket(BUCKET).key(ruta).versionId(version).bypassGovernanceRetention(true));
    }

    @Override
    void ponerAjeno(String ruta) {
        S3.putObject(b -> b.bucket(BUCKET).key(ruta), RequestBody.fromString("x"));
    }

    @Override
    List<String> archivosGuardados() {
        return S3.listObjectsV2Paginator(b -> b.bucket(BUCKET)).contents().stream().map(S3Object::key).toList();
    }

    private static String llave(String ruta) {
        return ruta.replaceFirst("_versiones/(.+)\\.[0-9a-f]{16}(\\.\\w+)$", "$1$2");
    }

    private static List<ObjectVersion> versiones(String prefijo) {
        return S3.listObjectVersionsPaginator(b -> b.bucket(BUCKET).prefix(prefijo)).versions().stream().toList();
    }

    // ------------------------------------------------------------------ donde S3 se comporta distinto

    /** Las versiones anteriores comparten llave con la vigente: en S3 el listado trae 12 llaves, no 13 archivos. */
    @Test
    @Override
    void verificarNoEncuentraDiferenciasDespuesDeSincronizar() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(5);
        correr(Solicitud.de("inicial"));
        ODOO.avanzar(Duration.ofDays(1));
        ODOO.corregirPdf(docs.get(0));
        ODOO.invalidar(docs.get(1));
        correr(Solicitud.de("incremental"));

        Indice.Corrida corrida = correr(Solicitud.de("verificar"));

        assertThat(diferencias(corrida)).isEmpty();
        assertThat(corrida.motivo()).isEqualTo("sin_diferencias");
        assertThat(contador(corrida, "archivos_verificados")).isEqualTo(13);
        assertThat(contador(corrida, "archivos_en_almacen")).isEqualTo(12);
        assertThat(versiones("prueba/")).hasSize(13);
    }

    /** Un objeto de S3 no se puede dañar: el que no cuadra se simula cambiando el hash del índice. */
    @Test
    @Override
    void verificarDetectaArchivosDanadosAusentesYSinIndice() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(3);
        correr(Solicitud.de("inicial"));
        String carpeta = "prueba/2026/11/01/";
        db.sql("UPDATE archivo SET sha256 = repeat('0', 64) WHERE ruta = ?")
                .param(carpeta + docs.get(0).codigo + ".pdf").update();
        borrar(carpeta + docs.get(1).codigo + ".json");
        ponerAjeno(carpeta + "ajeno.pdf");
        // guardado en otro bucket: en este falta
        db.sql("UPDATE copia_s3 SET bucket = 'otro' WHERE archivo_id = (SELECT id FROM archivo WHERE ruta = ?)")
                .param(carpeta + docs.get(2).codigo + ".pdf").update();

        Indice.Corrida corrida = correr(Solicitud.de("verificar"));

        assertThat(corrida.motivo()).isEqualTo("con_diferencias");
        assertThat(diferencias(corrida)).containsExactlyInAnyOrder(
                "sha256_distinto|" + docs.get(0).moveId + "|dte_pdf",
                "archivo_ausente|" + docs.get(1).moveId + "|dte_json",
                "archivo_ausente|" + docs.get(2).moveId + "|dte_pdf",
                "archivo_sin_indice|-|-");
    }

    // ------------------------------------------------------------------ copiar

    @Test
    void copiarSubeTodoElDiscoYRepetirNoSubeNada() throws IOException {
        List<ModuloFalso.Doc> docs = pasarADisco();
        String llave = "prueba/2026/11/01/" + docs.get(0).codigo + ".pdf";
        long descargas = ODOO.descargas();

        Indice.Corrida corrida = correr(Solicitud.de("copiar"));

        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(corrida.motivo()).isEqualTo("sin_diferencias");
        assertThat(contador(corrida, "archivos_copiados")).isEqualTo(9);
        assertThat(ODOO.descargas()).isEqualTo(descargas);
        assertThat(versiones("prueba/")).hasSize(9);
        for (Map<String, Object> fila : db.sql("SELECT ruta, sha256 FROM archivo").query().listOfRows()) {
            assertThat(sha256(leer((String) fila.get("ruta")))).isEqualTo(fila.get("sha256"));
        }
        // la corregida quedó encima de la original
        assertThat(versiones(llave)).hasSize(2);
        assertThat(S3.getObjectAsBytes(b -> b.bucket(BUCKET).key(llave)).asByteArray())
                .isEqualTo(docs.get(0).archivo("dte_pdf").contenido);
        assertThat(correr(Solicitud.de("verificar")).motivo()).isEqualTo("sin_diferencias");

        assertThat(contador(correr(Solicitud.de("copiar")), "archivos_copiados")).isZero();
        // aunque se pierda lo anotado (un corte entre S3 y la base), no se duplica ninguna versión vigente
        db.sql("DELETE FROM copia_s3 WHERE archivo_id IN (SELECT id FROM archivo WHERE vigente)").update();
        assertThat(contador(correr(Solicitud.de("copiar")), "archivos_copiados")).isEqualTo(8);
        assertThat(versiones("prueba/")).hasSize(9);
    }

    @Test
    void unaCopiaCortadaSigueDondeQuedo() throws IOException {
        pasarADisco();

        Indice.Corrida corrida = correr(new Solicitud("copiar", null, null, null, 4, null));
        assertThat(corrida.estado()).isEqualTo("DETENIDA");
        assertThat(corrida.motivo()).isEqualTo("limite_de_archivos");
        assertThat(versiones("prueba/")).hasSize(4);

        corrida = correr(new Solicitud("copiar", null, null, null, 0, null));
        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(contador(corrida, "archivos_copiados")).isEqualTo(5);
        assertThat(versiones("prueba/")).hasSize(9);
    }

    @Test
    void loQueNoCuadraConElIndiceNoSeSube() throws IOException {
        List<ModuloFalso.Doc> docs = pasarADisco();
        String carpeta = "prueba/2026/11/01/";
        Files.writeString(ALMACEN.resolve(carpeta + docs.get(1).codigo + ".pdf"), "%PDF-otro");
        Files.delete(ALMACEN.resolve(carpeta + docs.get(2).codigo + ".json"));

        Indice.Corrida corrida = correr(Solicitud.de("copiar"));

        assertThat(corrida.motivo()).isEqualTo("con_diferencias");
        assertThat(diferencias(corrida)).containsExactlyInAnyOrder(
                "sha256_distinto|" + docs.get(1).moveId + "|dte_pdf",
                "archivo_ausente|" + docs.get(2).moveId + "|dte_json");
        assertThat(contador(corrida, "archivos_copiados")).isEqualTo(7);
        assertThat(archivosGuardados()).hasSize(6).doesNotContain(carpeta + docs.get(1).codigo + ".pdf");
    }

    /** Una versión anterior que se arregla en disco y se copia tarde no puede quedar encima de la vigente. */
    @Test
    void unaVersionAnteriorCopiadaTardeNoTapaALaVigente() throws IOException {
        List<ModuloFalso.Doc> docs = pasarADisco();
        String anterior = db.sql("SELECT ruta FROM archivo WHERE NOT vigente").query(String.class).single();
        Path archivo = ALMACEN.resolve(anterior);
        byte[] original = Files.readAllBytes(archivo);
        Files.delete(archivo);
        correr(Solicitud.de("copiar"));

        Files.write(archivo, original);
        Indice.Corrida corrida = correr(Solicitud.de("copiar"));

        assertThat(contador(corrida, "archivos_copiados")).isEqualTo(2);
        String llave = "prueba/2026/11/01/" + docs.get(0).codigo + ".pdf";
        assertThat(S3.getObjectAsBytes(b -> b.bucket(BUCKET).key(llave)).asByteArray())
                .isEqualTo(docs.get(0).archivo("dte_pdf").contenido);
        assertThat(correr(Solicitud.de("verificar")).motivo()).isEqualTo("sin_diferencias");
    }

    /** Lo que solo está en otro bucket se vuelve a descargar de Odoo si se sincroniza sin copiar antes. */
    @Test
    void loQueFaltaEnEsteBucketSeDescargaDeNuevo() throws IOException {
        pasarADisco();
        long descargas = ODOO.descargas();

        Indice.Corrida corrida = correr(new Solicitud("rango", java.time.LocalDate.parse("2026-11-01"),
                java.time.LocalDate.parse("2026-11-30"), null, 0, null));

        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(ODOO.descargas() - descargas).isEqualTo(8);
        assertThat(contador(corrida, "versiones_nuevas")).isZero();
        assertThat(archivosGuardados()).hasSize(8);
    }

    /** Cuatro facturas, una con el PDF corregido, en disco y en el índice, y el bucket vacío: el final de la fase 1. */
    private List<ModuloFalso.Doc> pasarADisco() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(4);
        correr(Solicitud.de("inicial"));
        ODOO.avanzar(Duration.ofDays(1));
        ODOO.corregirPdf(docs.get(0));
        correr(Solicitud.de("incremental"));
        for (String ruta : db.sql("SELECT ruta FROM archivo").query(String.class).list()) {
            Path destino = ALMACEN.resolve(ruta);
            Files.createDirectories(destino.getParent());
            Files.write(destino, leer(ruta));
        }
        db.sql("TRUNCATE copia_s3").update();
        vaciarAlmacen();
        return docs;
    }
}
