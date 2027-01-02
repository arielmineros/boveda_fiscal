package bovedafiscal.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.FileSystemUtils;
import org.testcontainers.postgresql.PostgreSQLContainer;

import bovedafiscal.api.almacen.Hashes;
import bovedafiscal.api.config.BovedaProperties;
import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;
import bovedafiscal.api.sincronizacion.SincronizacionService;
import bovedafiscal.api.sincronizacion.SincronizacionService.Solicitud;

/** Las pruebas funcionales de la fase 1 (Fases.md), contra Postgres real y un módulo de Odoo simulado. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SincronizacionTest {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    static final ModuloFalso ODOO;
    static final Path ALMACEN;
    static final String ADMIN = "token-admin-de-prueba";

    static {
        POSTGRES.start();
        try {
            ODOO = new ModuloFalso();
            ALMACEN = Files.createTempDirectory("boveda-almacen");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void propiedades(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("boveda.almacen.raiz", ALMACEN::toString);
        r.add("boveda.admin.token", () -> ADMIN);
        r.add("boveda.admin.clave", () -> "clave-del-administrador");
        r.add("boveda.admin.clave-maestra", () -> "clave-maestra-solo-para-las-pruebas-0123456789");
        r.add("boveda.programacion.activa", () -> "false");
        r.add("boveda.sincronizacion.reintentos", () -> "2");
        r.add("boveda.clientes[0].codigo", () -> "prueba");
        r.add("boveda.clientes[0].url", ODOO::url);
        r.add("boveda.clientes[0].llave-ref", () -> "LLAVE_PRUEBA_IT");
        // ventana siempre abierta y ritmo alto: las pruebas no esperan
        r.add("boveda.clientes[0].ventana-inicio", () -> "00:00");
        r.add("boveda.clientes[0].ventana-fin", () -> "00:00");
        r.add("boveda.clientes[0].ritmo", () -> "500");
        r.add("LLAVE_PRUEBA_IT", () -> ModuloFalso.LLAVE);
    }

    @Autowired
    SincronizacionService servicio;
    @Autowired
    Indice indice;
    @Autowired
    JdbcClient db;
    @LocalServerPort
    int puerto;

    @BeforeEach
    void limpiar() throws IOException {
        db.sql("TRUNCATE usuario_empresa, copia_s3, documento_relacion, diferencia, anomalia, documento_estado_hist, archivo, documento, checkpoint, corrida RESTART IDENTITY")
                .update();
        ODOO.reiniciar();
        vaciarDisco();
        vaciarAlmacen();
    }

    // ------------------------------------------------------------------ el almacén; SincronizacionS3Test lo cambia

    static void vaciarDisco() throws IOException {
        try (Stream<Path> contenido = Files.list(ALMACEN)) {
            for (Path p : contenido.filter(p -> !p.getFileName().toString().equals(".tmp")).toList()) {
                FileSystemUtils.deleteRecursively(p);
            }
        }
    }

    void vaciarAlmacen() throws IOException {
    }

    /** El contenido de una ruta lógica, también de {@code _versiones/}. */
    byte[] leer(String ruta) throws IOException {
        return Files.readAllBytes(ALMACEN.resolve(ruta));
    }

    void borrar(String ruta) throws IOException {
        Files.delete(ALMACEN.resolve(ruta));
    }

    void ponerAjeno(String ruta) throws IOException {
        Files.writeString(ALMACEN.resolve(ruta), "x");
    }

    /** Sin contar las versiones anteriores. */
    List<String> archivosGuardados() {
        try (Stream<Path> todo = Files.walk(ALMACEN)) {
            return todo.filter(Files::isRegularFile).map(p -> ALMACEN.relativize(p).toString())
                    .filter(p -> !p.startsWith(".tmp") && !p.contains("/_versiones/")).toList();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ carga inicial e idempotencia

    @Test
    void cargaInicialGuardaLosArchivosEsperadosYRepetirNoDescargaNada() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(5);

        Indice.Corrida corrida = correr(Solicitud.de("inicial"));
        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(contador(corrida, "archivos_guardados")).isEqualTo(10);
        assertThat(archivosGuardados()).hasSize(10);
        for (ModuloFalso.Doc doc : docs) {
            String base = "prueba/2026/11/01/" + doc.codigo;
            assertThat(leer(base + ".json")).isEqualTo(doc.archivo("dte_json").contenido);
            assertThat(leer(base + ".pdf")).isEqualTo(doc.archivo("dte_pdf").contenido);
        }
        // el SHA-256 del índice es el del archivo en disco
        for (Map<String, Object> fila : db.sql("SELECT ruta, sha256 FROM archivo").query().listOfRows()) {
            assertThat(sha256(leer((String) fila.get("ruta")))).isEqualTo(fila.get("sha256"));
        }
        assertThat(indice.checkpoint(1).orElseThrow().inicialTerminada()).isTrue();

        long descargas = ODOO.descargas();
        Indice.Corrida otra = correr(new Solicitud("rango", LocalDate.parse("2026-11-01"),
                LocalDate.parse("2026-11-30"), null, null, null));
        assertThat(otra.estado()).isEqualTo("TERMINADA");
        assertThat(contador(otra, "archivos_sin_cambio")).isEqualTo(10);
        assertThat(ODOO.descargas()).isEqualTo(descargas);
        assertThat(db.sql("SELECT count(*) FROM archivo").query(Long.class).single()).isEqualTo(10);
    }

    @Test
    void elLimiteDeArchivosParaYLaSiguienteCorridaSigueSinRepetir() {
        List<ModuloFalso.Doc> docs = agregar(5);

        Indice.Corrida primera = correr(new Solicitud("inicial", null, null, null, 3, null));
        assertThat(primera.estado()).isEqualTo("DETENIDA");
        assertThat(primera.motivo()).isEqualTo("limite_de_archivos");
        assertThat(contador(primera, "archivos_descargados")).isEqualTo(3);
        assertThat(archivosGuardados()).hasSize(3);
        // el segundo documento quedó a medias: el checkpoint se queda en el primero
        assertThat(indice.checkpoint(1).orElseThrow().ultimoMoveId()).isEqualTo(docs.get(0).moveId);

        Indice.Corrida segunda = correr(new Solicitud("inicial", null, null, null, 3, null));
        assertThat(segunda.motivo()).isEqualTo("limite_de_archivos");
        assertThat(archivosGuardados()).hasSize(6);

        Indice.Corrida ultima = correr(new Solicitud("inicial", null, null, null, 0, null));
        assertThat(ultima.estado()).isEqualTo("TERMINADA");
        assertThat(archivosGuardados()).hasSize(10);
        assertThat(ODOO.descargas()).isEqualTo(10);
        assertThat(indice.checkpoint(1).orElseThrow().inicialTerminada()).isTrue();
    }

    // ------------------------------------------------------------------ reenvíos, versiones e invalidación

    @Test
    void unReenvioIdenticoNoCreaVersionYUnPdfCorregidoSi() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(3);
        correr(Solicitud.de("inicial"));
        byte[] original = docs.get(1).archivo("dte_pdf").contenido;

        ODOO.reenviar(docs.get(0), "dte_pdf");
        ODOO.corregirPdf(docs.get(1));
        long descargas = ODOO.descargas();
        Indice.Corrida incremental = correr(Solicitud.de("incremental"));

        assertThat(incremental.estado()).isEqualTo("TERMINADA");
        assertThat(ODOO.descargas() - descargas).isEqualTo(1);
        assertThat(contador(incremental, "versiones_nuevas")).isEqualTo(1);
        // el reenvío solo actualiza el adjunto de origen
        assertThat(db.sql("""
                SELECT a.odoo_attachment_id FROM archivo a JOIN documento d ON d.id = a.documento_id
                 WHERE d.odoo_move_id = ? AND a.rol = 'dte_pdf'""").param(docs.get(0).moveId)
                .query(Long.class).single()).isEqualTo(docs.get(0).archivo("dte_pdf").id);

        String carpeta = "prueba/2026/11/01/";
        String codigo = docs.get(1).codigo;
        assertThat(leer(carpeta + codigo + ".pdf")).isEqualTo(docs.get(1).archivo("dte_pdf").contenido);
        String anterior = carpeta + "_versiones/" + codigo + "." + Hashes.sha256(new java.io.ByteArrayInputStream(original))
                .substring(0, 16) + ".pdf";
        assertThat(leer(anterior)).isEqualTo(original);
        List<Map<String, Object>> versiones = db.sql("""
                SELECT a.version, a.vigente, a.ruta FROM archivo a JOIN documento d ON d.id = a.documento_id
                 WHERE d.odoo_move_id = ? AND a.rol = 'dte_pdf' ORDER BY a.version""")
                .param(docs.get(1).moveId).query().listOfRows();
        assertThat(versiones).hasSize(2);
        assertThat(versiones.get(0)).containsEntry("vigente", false).containsEntry("ruta", anterior);
        assertThat(versiones.get(1)).containsEntry("vigente", true).containsEntry("ruta", carpeta + codigo + ".pdf");
    }

    @Test
    void unProcesadoQuePasaAInvalidadoSumaSusArchivosDeInvalidacion() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(3);
        correr(Solicitud.de("inicial"));
        ODOO.avanzar(Duration.ofHours(20));
        ODOO.invalidar(docs.get(2));

        Indice.Corrida incremental = correr(Solicitud.de("incremental"));

        assertThat(incremental.estado()).isEqualTo("TERMINADA");
        assertThat(contador(incremental, "invalidados_nuevos")).isEqualTo(1);
        assertThat(db.sql("SELECT estado FROM documento WHERE odoo_move_id = ?").param(docs.get(2).moveId)
                .query(String.class).single()).isEqualTo("INVALIDADO");
        assertThat(db.sql("SELECT estado_anterior || '>' || estado_nuevo FROM documento_estado_hist")
                .query(String.class).list()).containsExactly("PROCESADO>INVALIDADO");
        String base = "prueba/2026/11/01/" + docs.get(2).codigo;
        assertThat(leer(base + ".invalidacion.json"))
                .isEqualTo(docs.get(2).archivo("invalidacion_json").contenido);
        assertThat(leer(base + ".invalidacion.pdf"))
                .isEqualTo(docs.get(2).archivo("invalidacion_pdf").contenido);
        // los originales siguen como estaban, en su versión 1
        assertThat(db.sql("SELECT count(*) FROM archivo WHERE version > 1").query(Long.class).single()).isZero();
        // la marca de agua avanzó a la hora de Odoo al empezar el incremental
        assertThat(indice.checkpoint(1).orElseThrow().marcaDeAgua()).isEqualTo(ODOO.hora);
    }

    @Test
    void elIncrementalPideSoloLoCambiadoDesdeLaMarcaMenosElTraslape() {
        agregar(2);
        Instant inicio = ODOO.hora;
        correr(Solicitud.de("inicial"));
        long ultimoAdjunto = ODOO.ultimoAdjunto();
        ODOO.peticiones.clear();

        correr(Solicitud.de("incremental"));

        assertThat(ODOO.peticiones).anyMatch(p -> p.startsWith("/boveda/v1/documentos?")
                && p.contains("modificado_desde=" + inicio.minus(Duration.ofHours(48)).toString().replace(":", "%3A"))
                && p.contains("adjunto_despues_de_id=" + ultimoAdjunto));
    }

    // ------------------------------------------------------------------ anomalías

    @Test
    void losArchivosDanadosOFaltantesQuedanComoAnomaliaYLaCorridaSigue() {
        List<ModuloFalso.Doc> docs = agregar(4);
        docs.get(0).archivo("dte_pdf").corrupto = true;
        docs.get(1).archivo("dte_json").faltante = true;
        docs.get(2).anomalias.add(Map.of("tipo", "falta_adjunto", "rol", "dte_pdf", "detalle", "Ningún adjunto"));
        docs.get(2).archivos.remove("dte_pdf");

        Indice.Corrida corrida = correr(Solicitud.de("inicial"));

        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(abiertas()).containsExactlyInAnyOrder(
                "sha1_no_coincide|dte_pdf|api", "archivo_faltante|dte_json|api", "falta_adjunto|dte_pdf|modulo");
        assertThat(archivosGuardados()).hasSize(5);

        // se arregla en Odoo: la siguiente pasada las cierra
        docs.get(0).archivo("dte_pdf").corrupto = false;
        docs.get(1).archivo("dte_json").faltante = false;
        docs.get(2).anomalias.clear();
        ODOO.corregirPdf(docs.get(2));
        Indice.Corrida otra = correr(new Solicitud("rango", LocalDate.parse("2026-11-01"),
                LocalDate.parse("2026-11-30"), null, null, null));

        assertThat(otra.estado()).isEqualTo("TERMINADA");
        assertThat(abiertas()).isEmpty();
        assertThat(archivosGuardados()).hasSize(8);
    }

    @Test
    void unCodigoDeGeneracionRepetidoEnOtroAsientoNoSeMezcla() {
        List<ModuloFalso.Doc> docs = agregar(2);
        docs.get(1).codigo = docs.get(0).codigo;

        correr(Solicitud.de("inicial"));

        assertThat(abiertas()).containsExactly("codigo_generacion_repetido||api");
        assertThat(db.sql("SELECT count(*) FROM archivo").query(Long.class).single()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ Odoo cargado, llave, candado, pausa

    @Test
    void siOdooPideEsperarSeEsperaYSeSigue() {
        agregar(2);
        ODOO.ocupado.set(2);

        Indice.Corrida corrida = correr(Solicitud.de("inicial"));

        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(contador(corrida, "esperas_odoo_ocupado")).isEqualTo(2);
        assertThat(archivosGuardados()).hasSize(4);
    }

    @Test
    void conLaLlaveIncorrectaFallaSinGuardarNada() {
        agregar(2);
        ODOO.llave = "otra-llave";

        Indice.Corrida corrida = correr(Solicitud.de("inicial"));

        assertThat(corrida.estado()).isEqualTo("FALLIDA");
        assertThat(corrida.error()).contains("401");
        assertThat(db.sql("SELECT count(*) FROM documento").query(Long.class).single()).isZero();
        assertThat(archivosGuardados()).isEmpty();
    }

    @Test
    void nuncaCorrenDosALaVezYUnaPausadaSeReanudaSinDuplicar() throws InterruptedException {
        agregar(6);
        ODOO.demora = Duration.ofMillis(150);

        Indice.Corrida corrida = servicio.lanzar("prueba", Solicitud.de("inicial"), "manual", false);
        assertThatThrownBy(() -> servicio.lanzar("prueba", new Solicitud("rango", LocalDate.parse("2026-01-01"),
                LocalDate.parse("2026-12-31"), null, null, null), "manual", false))
                .isInstanceOfSatisfying(ErrorDeSolicitud.class, e -> assertThat(e.estado()).isEqualTo(409));

        Thread.sleep(700);
        servicio.pausar(corrida.id());
        Indice.Corrida pausada = esperar(corrida.id());
        assertThat(pausada.estado()).isEqualTo("PAUSADA");
        assertThat(archivosGuardados().size()).isBetween(1, 11);

        ODOO.demora = Duration.ZERO;
        servicio.reanudar(corrida.id());
        Indice.Corrida terminada = esperar(corrida.id());
        assertThat(terminada.estado()).isEqualTo("TERMINADA");
        assertThat(archivosGuardados()).hasSize(12);
        assertThat(ODOO.descargas()).isEqualTo(12);
    }

    @Test
    void unaCorridaDeUnProcesoMuertoQuedaInterrumpidaYSePuedeReanudar() {
        agregar(2);
        db.sql("INSERT INTO corrida (cliente_id, modo, parametros, iniciada_por, estado) VALUES "
                + "(1, 'inicial', '{\"modo\": \"inicial\", \"max_archivos\": 0, \"en_seco\": false, "
                + "\"respetar_ventana\": false}', 'manual', 'EN_CURSO')").update();

        Indice.Corrida nueva = correr(new Solicitud("inicial", null, null, null, 1, null));
        assertThat(indice.corrida(1).orElseThrow().estado()).isEqualTo("INTERRUMPIDA");
        assertThat(nueva.motivo()).isEqualTo("limite_de_archivos");

        servicio.reanudar(1);
        assertThat(esperar(1).estado()).isEqualTo("TERMINADA");
        assertThat(archivosGuardados()).hasSize(4);
    }

    @Test
    void unaCorridaProgramadaParaAlCerrarseLaVentana() {
        agregar(2);
        LocalTime ahora = LocalTime.now(ZoneId.of("America/El_Salvador"));
        indice.registrar(new BovedaProperties.Cliente("cerrado", "Fuera de horario", null, ODOO.url(),
                "LLAVE_PRUEBA_IT", ahora.plusHours(2).withSecond(0).withNano(0).toString(),
                ahora.plusHours(3).withSecond(0).withNano(0).toString(), "America/El_Salvador",
                new java.math.BigDecimal("500"), 200, true, false));

        Indice.Corrida corrida = servicio.lanzar("cerrado", Solicitud.de("inicial"), "programada", true);
        Indice.Corrida final_ = esperar(corrida.id());

        assertThat(final_.estado()).isEqualTo("DETENIDA");
        assertThat(final_.motivo()).isEqualTo("fin_de_ventana");
        assertThat(archivosGuardados()).isEmpty();
    }

    // ------------------------------------------------------------------ otros modos

    @Test
    void enSecoSoloCuentaSinBajarNiEscribir() {
        agregar(3);

        Indice.Corrida corrida = correr(new Solicitud("inicial", null, null, null, null, true));

        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(contador(corrida, "documentos")).isEqualTo(3);
        assertThat(contador(corrida, "archivos")).isEqualTo(6);
        assertThat(ODOO.descargas()).isZero();
        assertThat(archivosGuardados()).isEmpty();
        assertThat(indice.checkpoint(1)).isEmpty();
    }

    @Test
    void unDocumentoPorCodigoDeGeneracion() {
        List<ModuloFalso.Doc> docs = agregar(5);

        Indice.Corrida corrida = correr(new Solicitud("documento", null, null, docs.get(3).codigo, null, null));
        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(archivosGuardados()).hasSize(2);

        // ya indexado: se pide solo ese, por su id en Odoo
        ODOO.peticiones.clear();
        correr(new Solicitud("documento", null, null, docs.get(3).codigo.toLowerCase(), null, null));
        assertThat(ODOO.peticiones).contains(
                "/boveda/v1/documentos?despues_de_id=" + (docs.get(3).moveId - 1) + "&limite=1");

        Indice.Corrida noEsta = correr(new Solicitud("documento", null, null, "NO-EXISTE", null, null));
        assertThat(noEsta.motivo()).isEqualTo("no_encontrado");
    }

    // ------------------------------------------------------------------ relaciones

    @Test
    void unaNotaDeCreditoQuedaRelacionadaConLasFacturasQueAjusta() throws Exception {
        List<ModuloFalso.Doc> docs = agregar(3);
        // la nota se guarda antes que una de sus facturas: la relación se resuelve al consultar
        ModuloFalso.Doc nota = ODOO.agregar(50);
        ODOO.notaDeCredito(nota, docs.get(0), docs.get(1));
        correr(Solicitud.de("inicial"));

        assertThat(archivosGuardados()).contains("prueba/2026/11/05/" + nota.codigo + ".json");
        long notaId = indice.documento(1, nota.codigo).orElseThrow().id();
        assertThat(indice.relacionesDe(notaId)).extracting(r -> r.get("tipo") + " " + r.get("numero_documento") + " "
                        + r.get("estado"))
                .containsExactly("documento_relacionado " + docs.get(0).codigo + " PROCESADO",
                        "documento_relacionado " + docs.get(1).codigo + " PROCESADO");
        assertThat(indice.relacionadoPor(1, docs.get(0).codigo)).extracting(r -> r.get("codigo_generacion"))
                .containsExactly(nota.codigo);
        assertThat(indice.relacionadoPor(1, docs.get(2).codigo)).isEmpty();

        HttpResponse<String> factura = pedir(HttpClient.newHttpClient(), "GET",
                "/api/admin/clientes/prueba/documentos?codigo_generacion=" + docs.get(1).codigo, ADMIN, null);
        assertThat(factura.body()).contains("\"relacionado_por\":[{", nota.codigo, "\"tipo\":\"documento_relacionado\"");
    }

    @Test
    void laInvalidacionGuardaSuCodigoYLaFacturaQueLaReemplaza() {
        List<ModuloFalso.Doc> docs = agregar(2);
        correr(Solicitud.de("inicial"));
        ODOO.avanzar(Duration.ofDays(1));
        docs.get(0).reemplazo = docs.get(1).codigo.toLowerCase();
        ODOO.invalidar(docs.get(0));
        correr(Solicitud.de("incremental"));

        String evento = "EV-" + docs.get(0).codigo;
        assertThat(indice.buscarDocumentos(1, evento.toLowerCase(), null, null, null, 5, 0)).extracting(d -> d.get("codigo_generacion"))
                .containsExactly(docs.get(0).codigo);
        long invalidada = indice.documento(1, docs.get(0).codigo).orElseThrow().id();
        assertThat(indice.relacionesDe(invalidada)).extracting(r -> r.get("tipo") + " " + r.get("numero_documento"))
                .containsExactly("reemplazo " + docs.get(1).codigo);
        assertThat(indice.relacionadoPor(1, docs.get(1).codigo)).extracting(r -> r.get("codigo_generacion"))
                .containsExactly(docs.get(0).codigo);
    }

    @Test
    void elModoRelacionesLasRehaceDesdeElAlmacenSinHablarConOdoo() {
        List<ModuloFalso.Doc> docs = agregar(2);
        ModuloFalso.Doc nota = ODOO.agregar(60);
        ODOO.notaDeCredito(nota, docs.get(0));
        ModuloFalso.Doc otra = ODOO.agregar(70);
        ModuloFalso.Doc ajena = ODOO.agregar(1);
        ODOO.notaDeCredito(otra, ajena);
        // cita una factura que Odoo ya no lista y la bóveda no tiene
        ODOO.quitar(ajena);
        ODOO.invalidar(docs.get(1));
        correr(Solicitud.de("inicial"));
        db.sql("DELETE FROM documento_relacion").update();
        db.sql("UPDATE documento SET codigo_invalidacion = NULL").update();
        long peticiones = ODOO.peticiones.size();

        Indice.Corrida corrida = correr(Solicitud.de("relaciones"));

        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(ODOO.peticiones).hasSize((int) peticiones);
        // dos facturas, dos notas y el evento de invalidación
        assertThat(contador(corrida, "json_leidos")).isEqualTo(5);
        assertThat(contador(corrida, "relaciones")).isEqualTo(2);
        assertThat(contador(corrida, "relaciones_encontradas")).isEqualTo(1);
        assertThat(contador(corrida, "relaciones_sin_documento")).isEqualTo(1);
        assertThat(contador(corrida, "codigos_de_invalidacion")).isEqualTo(1);
        assertThat(indice.relacionadoPor(1, docs.get(0).codigo)).hasSize(1);
    }

    // ------------------------------------------------------------------ verificar

    @Test
    void verificarNoEncuentraDiferenciasDespuesDeSincronizar() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(5);
        correr(Solicitud.de("inicial"));
        ODOO.avanzar(Duration.ofDays(1));
        ODOO.corregirPdf(docs.get(0));
        ODOO.invalidar(docs.get(1));
        correr(Solicitud.de("incremental"));
        long descargas = ODOO.descargas();
        var antes = indice.checkpoint(1);

        Indice.Corrida corrida = correr(Solicitud.de("verificar"));

        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(diferencias(corrida)).isEmpty();
        assertThat(corrida.motivo()).isEqualTo("sin_diferencias");
        // 5 documentos con JSON y PDF, 2 de invalidación y la versión anterior del PDF corregido
        assertThat(contador(corrida, "archivos_verificados")).isEqualTo(13);
        assertThat(contador(corrida, "archivos_en_almacen")).isEqualTo(13);
        assertThat(contador(corrida, "documentos_en_odoo")).isEqualTo(5);
        assertThat(ODOO.descargas()).isEqualTo(descargas);
        assertThat(indice.checkpoint(1)).isEqualTo(antes);
    }

    @Test
    void verificarDetectaArchivosDanadosAusentesYSinIndice() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(3);
        correr(Solicitud.de("inicial"));
        ODOO.avanzar(Duration.ofDays(1));
        ODOO.corregirPdf(docs.get(2));
        correr(Solicitud.de("incremental"));
        String carpeta = "prueba/2026/11/01/";
        // mismo tamaño, un byte distinto: solo el hash lo nota
        Path danado = ALMACEN.resolve(carpeta + docs.get(0).codigo + ".pdf");
        byte[] bytes = Files.readAllBytes(danado);
        bytes[bytes.length - 2] ^= 1;
        Files.write(danado, bytes);
        Files.delete(ALMACEN.resolve(carpeta + docs.get(1).codigo + ".json"));
        Files.writeString(ALMACEN.resolve(carpeta + "ajeno.pdf"), "x");
        try (Stream<Path> versiones = Files.list(ALMACEN.resolve(carpeta + "_versiones"))) {
            Files.delete(versiones.findFirst().orElseThrow());
        }

        Indice.Corrida corrida = correr(Solicitud.de("verificar"));

        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(corrida.motivo()).isEqualTo("con_diferencias");
        assertThat(diferencias(corrida)).containsExactlyInAnyOrder(
                "sha256_distinto|" + docs.get(0).moveId + "|dte_pdf",
                "archivo_ausente|" + docs.get(1).moveId + "|dte_json",
                "archivo_ausente|" + docs.get(2).moveId + "|dte_pdf",
                "archivo_sin_indice|-|-");
        // no corrige nada
        assertThat(danado).hasBinaryContent(bytes);
        assertThat(archivosGuardados()).contains(carpeta + "ajeno.pdf");
    }

    @Test
    void verificarDetectaLoQueNoCuadraConOdoo() {
        List<ModuloFalso.Doc> docs = agregar(6);
        correr(Solicitud.de("inicial"));
        db.sql("DELETE FROM archivo WHERE documento_id = (SELECT id FROM documento WHERE odoo_move_id = ?)")
                .param(docs.get(0).moveId).update();
        db.sql("DELETE FROM documento WHERE odoo_move_id = ?").param(docs.get(0).moveId).update();
        db.sql("DELETE FROM archivo WHERE rol = 'dte_pdf' AND documento_id = "
                + "(SELECT id FROM documento WHERE odoo_move_id = ?)").param(docs.get(1).moveId).update();
        db.sql("UPDATE archivo SET odoo_sha1 = repeat('0', 40) WHERE rol = 'dte_json' AND documento_id = "
                + "(SELECT id FROM documento WHERE odoo_move_id = ?)").param(docs.get(2).moveId).update();
        db.sql("UPDATE documento SET estado = 'INVALIDADO' WHERE odoo_move_id = ?").param(docs.get(3).moveId).update();
        ODOO.quitar(docs.get(4));
        ODOO.sinContar = 2;
        // todo eso es anterior a la última sincronización: no puede pasar por pendiente
        db.sql("UPDATE checkpoint SET marca_de_agua = marca_de_agua + interval '1 hour'").update();

        Indice.Corrida corrida = correr(Solicitud.de("verificar"));

        assertThat(corrida.motivo()).isEqualTo("con_diferencias");
        assertThat(diferencias(corrida)).containsExactlyInAnyOrder(
                "archivo_sin_indice|-|-", "archivo_sin_indice|-|-", "archivo_sin_indice|-|-",
                "documento_faltante|" + docs.get(0).moveId + "|-",
                "archivo_faltante|" + docs.get(1).moveId + "|dte_pdf",
                "archivo_desactualizado|" + docs.get(2).moveId + "|dte_json",
                "estado_distinto|" + docs.get(3).moveId + "|-",
                "documento_no_esta_en_odoo|" + docs.get(4).moveId + "|-",
                "conteo_no_cuadra|-|-");
    }

    @Test
    void verificarSeparaLoPendienteYLoYaExplicado() {
        List<ModuloFalso.Doc> docs = agregar(4);
        docs.get(0).archivo("dte_pdf").faltante = true;
        docs.get(1).codigo = null;
        docs.get(2).codigo = docs.get(3).codigo;
        correr(Solicitud.de("inicial"));
        ODOO.avanzar(Duration.ofHours(10));
        db.sql("UPDATE checkpoint SET marca_de_agua = marca_de_agua + interval '1 hour'").update();

        Indice.Corrida explicada = correr(Solicitud.de("verificar"));
        assertThat(diferencias(explicada)).isEmpty();
        assertThat(explicada.motivo()).isEqualTo("sin_diferencias");
        assertThat(contador(explicada, "explicadas")).isEqualTo(3);
        assertThat(contador(explicada, "anomalias_abiertas")).isEqualTo(indice.anomaliasAbiertas(1)).isPositive();

        // la factura del día y la invalidación que el incremental de esta noche todavía no ha visto
        ODOO.agregar(900);
        ODOO.invalidar(docs.get(0));
        Indice.Corrida pendiente = correr(Solicitud.de("verificar"));
        assertThat(diferencias(pendiente)).isEmpty();
        assertThat(pendiente.motivo()).isEqualTo("solo_pendientes");
        assertThat(contador(pendiente, "documentos_pendientes")).isEqualTo(2);
    }

    @Test
    void verificarRecorreVariasPaginasYConLaCargaAMediasDiceQueFalta() {
        agregar(450);
        correr(new Solicitud("inicial", null, null, null, 500, null));

        Indice.Corrida corrida = correr(Solicitud.de("verificar"));

        assertThat(diferencias(corrida)).isEmpty();
        assertThat(corrida.motivo()).isEqualTo("solo_pendientes");
        assertThat(contador(corrida, "paginas")).isEqualTo(3);
        assertThat(contador(corrida, "documentos_en_odoo")).isEqualTo(450);
        assertThat(contador(corrida, "archivos_verificados")).isEqualTo(500);
        assertThat(contador(corrida, "documentos_pendientes")).isEqualTo(200);
    }

    @Test
    void siOdooNoRespondeQuedaLoDelAlmacenYAlReanudarEmpiezaDeCero() throws IOException {
        List<ModuloFalso.Doc> docs = agregar(2);
        correr(Solicitud.de("inicial"));
        borrar("prueba/2026/11/01/" + docs.get(0).codigo + ".pdf");
        ODOO.llave = "otra";

        Indice.Corrida corrida = correr(Solicitud.de("verificar"));
        assertThat(corrida.estado()).isEqualTo("FALLIDA");
        assertThat(diferencias(corrida)).containsExactly("archivo_ausente|" + docs.get(0).moveId + "|dte_pdf");

        ODOO.llave = ModuloFalso.LLAVE;
        servicio.reanudar(corrida.id());
        corrida = esperar(corrida.id());
        assertThat(corrida.estado()).isEqualTo("TERMINADA");
        assertThat(corrida.motivo()).isEqualTo("con_diferencias");
        assertThat(contador(corrida, "archivos_verificados")).isEqualTo(4);
        assertThat(diferencias(corrida)).hasSize(1);
    }

    @Test
    void verificarPorLaApiMuestraLasDiferencias() throws Exception {
        agregar(1);
        correr(Solicitud.de("inicial"));
        ponerAjeno("prueba/ajeno.txt");
        HttpClient http = HttpClient.newHttpClient();
        String ruta = "/api/admin/clientes/prueba/sincronizaciones";

        assertThat(pedir(http, "POST", ruta, ADMIN, "{\"modo\": \"verificar\", \"en_seco\": true}").statusCode())
                .isEqualTo(400);
        HttpResponse<String> lanzada = pedir(http, "POST", ruta, ADMIN, "{\"modo\": \"verificar\"}");
        assertThat(lanzada.statusCode()).isEqualTo(202);
        long id = Long.parseLong(lanzada.body().replaceAll("(?s).*?\"id\":(\\d+).*", "$1"));
        esperar(id);
        assertThat(pedir(http, "GET", "/api/admin/sincronizaciones/" + id, ADMIN, null).body())
                .contains("\"motivo\":\"con_diferencias\"", "\"tipo\":\"archivo_sin_indice\"", "prueba/ajeno.txt");
    }

    // ------------------------------------------------------------------ API de administración

    @Test
    void laApiDeAdministracionExigeElTokenYLanzaCorridas() throws Exception {
        List<ModuloFalso.Doc> docs = agregar(2);
        HttpClient http = HttpClient.newHttpClient();

        assertThat(pedir(http, "GET", "/api/admin/clientes", null, null).statusCode()).isEqualTo(401);
        assertThat(pedir(http, "GET", "/api/admin/clientes", "otro", null).statusCode()).isEqualTo(401);
        assertThat(pedir(http, "POST", "/api/admin/clientes/prueba/sincronizaciones", ADMIN, "{\"modo\": \"todo\"}")
                .statusCode()).isEqualTo(400);

        HttpResponse<String> lanzada = pedir(http, "POST", "/api/admin/clientes/prueba/sincronizaciones", ADMIN,
                "{\"modo\": \"rango\", \"desde\": \"2026-11-01\", \"hasta\": \"2026-11-30\", \"max_archivos\": 3}");
        assertThat(lanzada.statusCode()).isEqualTo(202);
        assertThat(lanzada.body()).contains("\"modo\":\"rango\"", "\"max_archivos\":3");
        long id = Long.parseLong(lanzada.body().replaceAll("(?s).*?\"id\":(\\d+).*", "$1"));
        esperar(id);

        HttpResponse<String> consulta = pedir(http, "GET", "/api/admin/sincronizaciones/" + id, ADMIN, null);
        assertThat(consulta.statusCode()).isEqualTo(200);
        assertThat(consulta.body()).contains("\"estado\":\"DETENIDA\"", "\"motivo\":\"limite_de_archivos\"",
                "\"archivos_descargados\":3");

        HttpResponse<String> documento = pedir(http, "GET",
                "/api/admin/clientes/prueba/documentos?codigo_generacion=" + docs.get(0).codigo, ADMIN, null);
        assertThat(documento.body()).contains(docs.get(0).codigo, "\"fecha_emision\":\"2026-11-15\"", "\"sha256\"");

        HttpResponse<String> clientes = pedir(http, "GET", "/api/admin/clientes", ADMIN, null);
        assertThat(clientes.body()).contains("\"codigo\":\"prueba\"", "\"version_odoo\":\"19.0\"");
    }

    @Test
    void losArchivosGuardadosSeConsultanYDescarganPorLaApi() throws Exception {
        List<ModuloFalso.Doc> docs = agregar(2);
        correr(Solicitud.de("inicial"));
        HttpClient http = HttpClient.newHttpClient();
        String base = "/api/admin/clientes/prueba/";

        String lista = pedir(http, "GET", base + "documentos?desde=2026-11-01&hasta=2026-11-30&limite=1", ADMIN, null)
                .body();
        String pagina2 = pedir(http, "GET", base + "documentos?limite=1&pagina=2", ADMIN, null).body();
        assertThat(lista).contains(docs.get(1).codigo).doesNotContain(docs.get(0).codigo);
        assertThat(pagina2).contains(docs.get(0).codigo).doesNotContain(docs.get(1).codigo);
        assertThat(pedir(http, "GET", base + "documentos?desde=2027-01-01", ADMIN, null).body()).isEqualTo("[]");

        // por un pedazo del número de control, en minúsculas y sin guiones
        String control = db.sql("SELECT numero_control FROM documento WHERE codigo_generacion = ?")
                .param(docs.get(0).codigo).query(String.class).single();
        String pedazo = control.substring(control.length() - 8).replace("-", "").toLowerCase();
        assertThat(pedir(http, "GET", base + "documentos?numero_control=" + pedazo, ADMIN, null).body())
                .contains(control);
        assertThat(pedir(http, "GET", base + "documentos?numero_control=no-existe", ADMIN, null).body())
                .isEqualTo("[]");
        assertThat(pedir(http, "GET", base + "documentos?numero_control=%25", ADMIN, null).body()).isEqualTo("[]");

        for (Map<String, Object> fila : db.sql("SELECT id, ruta FROM archivo").query().listOfRows()) {
            String ruta = (String) fila.get("ruta");
            HttpResponse<String> archivo = pedir(http, "GET", base + "archivos/" + fila.get("id"), ADMIN, null);
            assertThat(archivo.statusCode()).isEqualTo(200);
            assertThat(archivo.body().getBytes(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(leer(ruta));
            assertThat(archivo.headers().firstValue("Content-Disposition").orElseThrow())
                    .contains(ruta.substring(ruta.lastIndexOf('/') + 1));
        }
        assertThat(pedir(http, "GET", base + "archivos/1", null, null).statusCode()).isEqualTo(401);
        assertThat(pedir(http, "GET", base + "archivos/999999", ADMIN, null).statusCode()).isEqualTo(404);
    }

    @Test
    void sinSesionNoSePasaAunqueLaDireccionSeEscribaDistinto() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        for (String ruta : List.of("/api/admin/clientes", "/api/%61dmin/clientes", "/api;x/admin/clientes",
                "/api/admin;x/clientes", "/api/empresa/documentos", "/api/%65mpresa/documentos")) {
            assertThat(pedir(http, "GET", ruta, null, null).statusCode()).as(ruta).isIn(400, 401, 404);
        }
    }

    @Test
    void elUsuarioDeUnaEmpresaSoloConsultaSusDocumentos() throws Exception {
        List<ModuloFalso.Doc> docs = agregar(1);
        correr(Solicitud.de("inicial"));
        HttpClient http = HttpClient.newHttpClient();
        String acceso = "/api/admin/clientes/prueba/usuario";

        assertThat(pedir(http, "PUT", acceso, ADMIN, "{\"usuario\":\"admin\",\"clave\":\"una-clave-larga\"}")
                .statusCode()).isEqualTo(409);
        assertThat(pedir(http, "PUT", acceso, ADMIN, "{\"usuario\":\"cliente\",\"clave\":\"corta\"}").statusCode())
                .isEqualTo(400);
        assertThat(pedir(http, "PUT", acceso, ADMIN, "{\"usuario\":\"Cliente\",\"clave\":\"una-clave-larga\"}")
                .statusCode()).isEqualTo(204);

        assertThat(pedir(http, "POST", "/api/sesion", null, "{\"usuario\":\"cliente\",\"clave\":\"otra-clave-mala\"}")
                .statusCode()).isEqualTo(401);
        String token = token(pedir(http, "POST", "/api/sesion", null,
                "{\"usuario\":\"cliente\",\"clave\":\"una-clave-larga\"}"));
        assertThat(pedir(http, "GET", "/api/empresa/documentos", token, null).body()).contains(docs.get(0).codigo);
        long archivo = db.sql("SELECT min(id) FROM archivo").query(Long.class).single();
        assertThat(pedir(http, "GET", "/api/empresa/archivos/" + archivo, token, null).statusCode()).isEqualTo(200);

        for (String[] vedada : new String[][] {{"GET", "/api/admin/clientes"}, {"GET", "/api/admin/estado"},
                {"GET", "/api/admin/clientes/prueba/documentos"}, {"POST", "/api/admin/clientes/prueba/sincronizaciones"},
                {"PUT", "/api/admin/clientes/prueba"}, {"POST", "/api/admin/clientes"}, {"GET", "/api/%61dmin/estado"}}) {
            assertThat(pedir(http, vedada[0], vedada[1], token, "{}").statusCode()).as(vedada[1]).isEqualTo(403);
        }

        // otra empresa no ve nada de la primera, ni pidiendo el archivo por su id
        assertThat(pedir(http, "POST", "/api/admin/clientes", ADMIN, """
                {"codigo":"otra","nombre":"Otra","url":"https://otra.invalid","llave":"x","ventana_inicio":"22:00",
                 "ventana_fin":"05:00"}""").statusCode()).isIn(201, 409);
        assertThat(pedir(http, "PUT", "/api/admin/clientes/otra/usuario", ADMIN,
                "{\"usuario\":\"vecino\",\"clave\":\"una-clave-larga\"}").statusCode()).isEqualTo(204);
        String vecino = token(pedir(http, "POST", "/api/sesion", null,
                "{\"usuario\":\"vecino\",\"clave\":\"una-clave-larga\"}"));
        assertThat(pedir(http, "GET", "/api/empresa/documentos", vecino, null).body()).isEqualTo("[]");
        assertThat(pedir(http, "GET", "/api/empresa/archivos/" + archivo, vecino, null).statusCode()).isEqualTo(404);

        // quitar el acceso cierra la sesión abierta
        assertThat(pedir(http, "DELETE", acceso, ADMIN, null).statusCode()).isEqualTo(204);
        assertThat(pedir(http, "GET", "/api/empresa/documentos", token, null).statusCode()).isEqualTo(401);
    }

    @Test
    void elAdministradorEntraConUsuarioYClave() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        String token = token(pedir(http, "POST", "/api/sesion", null,
                "{\"usuario\":\"admin\",\"clave\":\"clave-del-administrador\"}"));
        assertThat(pedir(http, "GET", "/api/admin/clientes", token, null).statusCode()).isEqualTo(200);
        assertThat(pedir(http, "GET", "/api/empresa/documentos", token, null).statusCode()).isEqualTo(403);
        assertThat(pedir(http, "DELETE", "/api/sesion", token, null).statusCode()).isEqualTo(204);
        assertThat(pedir(http, "GET", "/api/admin/clientes", token, null).statusCode()).isEqualTo(401);
    }

    private static String token(HttpResponse<String> respuesta) {
        assertThat(respuesta.statusCode()).isEqualTo(200);
        return respuesta.body().replaceAll("(?s).*?\"token\":\"([^\"]+)\".*", "$1");
    }

    // ------------------------------------------------------------------ ayudas

    List<ModuloFalso.Doc> agregar(int cuantos) {
        return java.util.stream.IntStream.rangeClosed(1, cuantos).mapToObj(i -> ODOO.agregar(100L + i * 7)).toList();
    }

    Indice.Corrida correr(Solicitud solicitud) {
        return esperar(servicio.lanzar("prueba", solicitud, "manual", false).id());
    }

    Indice.Corrida esperar(long id) {
        long limite = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < limite) {
            Indice.Corrida corrida = indice.corrida(id).orElseThrow();
            if (!corrida.estado().equals("EN_CURSO") && !servicio.enCurso(corrida.clienteId())) {
                return corrida;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("la corrida " + id + " no terminó");
    }

    static String sha256(byte[] contenido) throws IOException {
        return Hashes.sha256(new java.io.ByteArrayInputStream(contenido));
    }

    static long contador(Indice.Corrida corrida, String clave) {
        String patron = "\"" + clave + "\": ";
        int i = corrida.contadores().indexOf(patron);
        return i < 0 ? 0 : Long.parseLong(corrida.contadores().substring(i + patron.length()).split("[,}]")[0].strip());
    }

    List<String> diferencias(Indice.Corrida corrida) {
        return db.sql("SELECT concat_ws('|', tipo, coalesce(odoo_move_id::text, '-'), coalesce(rol, '-')) "
                + "FROM diferencia WHERE corrida_id = ?").param(corrida.id()).query(String.class).list();
    }

    private List<String> abiertas() {
        return db.sql("SELECT tipo || '|' || rol || '|' || origen FROM anomalia WHERE NOT resuelta")
                .query(String.class).list();
    }

    @Test
    void desdeLaWebSeAgregaUnaEmpresaSinQueLaLlaveVuelvaASalir() throws Exception {
        agregar(1);
        HttpClient http = HttpClient.newHttpClient();
        String datos = "\"nombre\": \"Desde la web\", \"url\": \"%s\", \"ventana_inicio\": \"23:00\", "
                + "\"ventana_fin\": \"04:00\", \"programada\": false";
        String iguales = datos.formatted(ODOO.url());
        try {
            String alta = "{\"codigo\": \"web1\", \"llave\": \"" + ModuloFalso.LLAVE + "\", " + iguales + "}";
            assertThat(pedir(http, "POST", "/api/admin/clientes", null, alta).statusCode()).isEqualTo(401);
            assertThat(pedir(http, "POST", "/api/admin/clientes", ADMIN, alta).statusCode()).isEqualTo(201);
            assertThat(pedir(http, "POST", "/api/admin/clientes", ADMIN, alta).statusCode()).isEqualTo(409);

            String lista = pedir(http, "GET", "/api/admin/clientes", ADMIN, null).body();
            assertThat(lista).contains("\"web1\"", "\"ventana_inicio\":\"23:00\"", "\"tiene_llave\":true")
                    .doesNotContain(ModuloFalso.LLAVE);
            assertThat(db.sql("SELECT llave_cifrada FROM cliente_conexion x JOIN cliente c ON c.id = x.cliente_id "
                    + "WHERE c.codigo = 'web1'").query(byte[].class).single())
                    .asString(java.nio.charset.StandardCharsets.ISO_8859_1).doesNotContain(ModuloFalso.LLAVE);

            // la llave guardada sirve para hablar con Odoo
            Indice.Corrida corrida = servicio.lanzar("web1", Solicitud.de("inicial"), "manual", false);
            assertThat(esperar(corrida.id()).estado()).isEqualTo("TERMINADA");

            // editar sin llave la conserva, pero no si cambia la dirección
            assertThat(pedir(http, "PUT", "/api/admin/clientes/web1", ADMIN, "{" + iguales + "}").statusCode())
                    .isEqualTo(204);
            assertThat(pedir(http, "PUT", "/api/admin/clientes/web1", ADMIN,
                    "{" + datos.formatted("https://otro.example.com") + "}").statusCode()).isEqualTo(400);
            assertThat(pedir(http, "PUT", "/api/admin/clientes/web1", ADMIN,
                    "{" + datos.formatted("http://otro.example.com") + ", \"llave\": \"x\"}").statusCode())
                    .isEqualTo(400);

            // el archivo de configuración no pisa lo que se editó en la web
            indice.registrar(new BovedaProperties.Cliente("web1", "Del archivo", null, "https://archivo.example.com",
                    "OTRA", "01:00", "02:00", "America/El_Salvador", new java.math.BigDecimal("3"), 200, true, true));
            assertThat(indice.cliente("web1").orElseThrow().nombre()).isEqualTo("Desde la web");
        } finally {
            db.sql("TRUNCATE usuario_empresa, copia_s3, documento_relacion, diferencia, anomalia, documento_estado_hist, archivo, "
                    + "documento, checkpoint, corrida RESTART IDENTITY").update();
            db.sql("DELETE FROM cliente_conexion WHERE cliente_id IN (SELECT id FROM cliente WHERE codigo = 'web1')")
                    .update();
            db.sql("DELETE FROM cliente WHERE codigo = 'web1'").update();
        }
    }

    private HttpResponse<String> pedir(HttpClient http, String metodo, String ruta, String token, String cuerpo)
            throws IOException, InterruptedException {
        HttpRequest.Builder peticion = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + ruta))
                .method(metodo, cuerpo == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(cuerpo))
                .header("Content-Type", "application/json");
        if (token != null) {
            peticion.header("Authorization", "Bearer " + token);
        }
        return http.send(peticion.build(), HttpResponse.BodyHandlers.ofString());
    }
}
