package bovedafiscal.api.sincronizacion;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import bovedafiscal.api.almacen.AlmacenDocumentos;
import bovedafiscal.api.almacen.Rol;
import bovedafiscal.api.almacen.RutaLogica;
import bovedafiscal.api.config.BovedaProperties;
import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.indice.Indice.ArchivoIndice;
import bovedafiscal.api.indice.Indice.Checkpoint;
import bovedafiscal.api.indice.Indice.DocumentoIndice;
import bovedafiscal.api.indice.Relaciones;
import bovedafiscal.api.modulo.ClienteModulo;
import bovedafiscal.api.modulo.Contrato;
import bovedafiscal.api.modulo.ModuloException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Una ejecución de una corrida. Recorre el listado del módulo por id ascendente y, por cada documento, descarga solo
 * lo que falta, lo verifica, lo guarda y lo anota en el índice. El avance se anota cada pocos segundos y al parar,
 * así que una corrida cortada sigue donde quedó; repetir un documento no duplica nada.
 */
final class Sincronizador {

    private static final Logger log = LoggerFactory.getLogger(Sincronizador.class);
    private static final Duration CADA_CUANTO_ANOTAR = Duration.ofSeconds(5);
    private static final String PROCESADO = "PROCESADO";
    private static final String INVALIDADO = "INVALIDADO";

    /**
     * Lo que comparten todas las corridas.
     *
     * @param disco de dónde copia el modo copiar; null si el almacén ya es el disco
     */
    record Dependencias(
            Indice indice, AlmacenDocumentos almacen, AlmacenDocumentos disco, TransactionTemplate tx, JsonMapper json,
            BovedaProperties.Sincronizacion conf) {
    }

    /** Una corrida que para sin error: pausa, límite de archivos, fin de la ventana o apagado. */
    private static final class Parada extends RuntimeException {
        final String estado;
        final String motivo;

        Parada(String estado, String motivo) {
            super(motivo, null, false, false);
            this.estado = estado;
            this.motivo = motivo;
        }
    }

    @FunctionalInterface
    private interface Llamada<T> {
        T hacer() throws IOException, InterruptedException;
    }

    private final Dependencias d;
    private final Indice.ClienteRegistrado cliente;
    private final ClienteModulo modulo;
    private final long corridaId;
    private final Contadores contadores;
    private final Ritmo ritmo;
    private final Ventana ventana;
    private final AtomicReference<String> parada;
    private Parametros p;
    private Checkpoint checkpoint;
    /** Último documento terminado. */
    private Long cursor;
    private int descargadosAhora;
    private long ultimoAviso = System.nanoTime();

    Sincronizador(Dependencias d, Indice.ClienteRegistrado cliente, ClienteModulo modulo, long corridaId,
                  Parametros p, Long cursor, Contadores contadores, Ritmo ritmo, Ventana ventana,
                  AtomicReference<String> parada) {
        this.d = d;
        this.cliente = cliente;
        this.modulo = modulo;
        this.corridaId = corridaId;
        this.p = p;
        this.cursor = cursor;
        this.contadores = contadores;
        this.ritmo = ritmo;
        this.ventana = ventana;
        this.parada = parada;
    }

    void ejecutar() {
        String estado = "TERMINADA";
        String motivo = null;
        String error = null;
        try {
            recorrer();
        } catch (Parada e) {
            estado = e.estado;
            motivo = e.motivo;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            estado = "DETENIDA";
            motivo = "apagado";
        } catch (IOException | RuntimeException e) {
            estado = "FALLIDA";
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("Corrida {} ({}): falló", corridaId, cliente.codigo(), e);
        } finally {
            try {
                anotarAvance(true);
            } finally {
                d.indice().cerrarCorrida(corridaId, estado, motivo, error);
            }
        }
        if (Parametros.RELACIONES.equals(p.modo())) {
            log.info("Corrida {} ({}, relaciones): {}. JSON leídos {}, relaciones {} ({} con el documento en la "
                            + "bóveda), ilegibles {}", corridaId, cliente.codigo(), estado,
                    contadores.valor("json_leidos"), contadores.valor("relaciones"),
                    contadores.valor("relaciones_encontradas"), contadores.valor("relaciones_ilegibles"));
            return;
        }
        if (Parametros.VERIFICAR.equals(p.modo())) {
            log.info("Corrida {} ({}, verificar): {}{}. Archivos verificados {} ({} KB), documentos en Odoo {}, "
                            + "diferencias {}, pendientes de sincronizar {}, anomalías abiertas {}",
                    corridaId, cliente.codigo(), estado, motivo == null ? "" : " " + motivo,
                    contadores.valor("archivos_verificados"), contadores.valor("bytes_verificados") / 1024,
                    contadores.valor("documentos_en_odoo"), contadores.valor("diferencias"),
                    contadores.valor("documentos_pendientes"), contadores.valor("anomalias_abiertas"));
            return;
        }
        if (Parametros.COPIAR.equals(p.modo())) {
            log.info("Corrida {} ({}, copiar): {}{}. Copiados {} ({} KB), con problema {}. Almacén: {}", corridaId,
                    cliente.codigo(), estado, motivo == null ? "" : " " + motivo,
                    contadores.valor("archivos_copiados"), contadores.valor("bytes_copiados") / 1024,
                    contadores.valor("archivos_con_problema"), d.almacen().ubicacion(cliente.codigo()));
            return;
        }
        log.info("Corrida {} ({}, {}{}): {}{}. Documentos {}, descargados {} ({} KB), sin cambio {}, "
                        + "versiones nuevas {}, anomalías {}. Almacén: {}",
                corridaId, cliente.codigo(), p.modo(), p.enSeco() ? ", en seco" : "", estado,
                motivo == null ? "" : " por " + motivo, contadores.valor("documentos"),
                contadores.valor("archivos_descargados"), contadores.valor("bytes_descargados") / 1024,
                contadores.valor("archivos_sin_cambio"), contadores.valor("versiones_nuevas"),
                contadores.valor("anomalias"), d.almacen().ubicacion(cliente.codigo()));
    }

    // ------------------------------------------------------------------ recorrido

    private void recorrer() throws IOException, InterruptedException {
        if (Parametros.VERIFICAR.equals(p.modo())) {
            throw new Parada("TERMINADA",
                    new Verificador(this, d.indice(), d.almacen(), cliente, corridaId, contadores).verificar());
        }
        if (Parametros.RELACIONES.equals(p.modo())) {
            new Relacionador(this, d.indice(), cliente, contadores).reconstruir();
            return;
        }
        if (Parametros.COPIAR.equals(p.modo())) {
            if (!new Copiador(this, d.indice(), d.disco(), d.almacen(), cliente, corridaId, contadores)
                    .copiar(p.maxArchivos())) {
                throw new Parada("DETENIDA", "limite_de_archivos");
            }
            throw new Parada("TERMINADA",
                    contadores.valor("archivos_con_problema") > 0 ? "con_diferencias" : "sin_diferencias");
        }
        Contrato.Info info = pedirInfo();
        d.indice().anotarVersiones(cliente.id(), info.odoo(), info.modulo());
        long desde = preparar(info);
        int lote = cliente.tamanoLote();
        if (Parametros.DOCUMENTO.equals(p.modo()) && cursor == null) {
            // si ya está en el índice se sabe su id en Odoo y basta con pedir ese
            String buscado = p.codigoGeneracion().strip();
            var conocido = d.indice().documento(cliente.id(), buscado)
                    .or(() -> d.indice().documento(cliente.id(), buscado.toUpperCase()));
            if (conocido.isPresent()) {
                desde = conocido.get().odooMoveId() - 1;
                lote = 1;
            }
        }

        long despuesDe = cursor != null ? cursor : desde;
        boolean encontrado = false;
        while (true) {
            Contrato.Pagina pagina = pedirPagina(despuesDe, lote);

            for (Contrato.Documento documento : pagina.documentos()) {
                revisarParada();
                if (acepta(documento)) {
                    if (p.enSeco()) {
                        contar(documento);
                    } else {
                        procesar(documento);
                    }
                    encontrado = Parametros.DOCUMENTO.equals(p.modo());
                }
                cursor = documento.moveId();
                anotarAvance(false);
                if (encontrado) {
                    break;
                }
            }
            if (encontrado || lote == 1 && Parametros.DOCUMENTO.equals(p.modo())
                    || pagina.siguienteDespuesDeId() == null) {
                break;
            }
            despuesDe = pagina.siguienteDespuesDeId();
        }
        if (Parametros.DOCUMENTO.equals(p.modo()) && !encontrado) {
            throw new Parada("TERMINADA", "no_encontrado");
        }
        terminar();
    }

    Contrato.Info pedirInfo() throws IOException, InterruptedException {
        Contrato.Info info = conReintentos(() -> {
            ritmo.esperarTurno();
            return modulo.info();
        });
        if (!Contrato.VERSION.equals(info.contrato())) {
            throw new IllegalStateException("El módulo habla el contrato " + info.contrato() + ", no " + Contrato.VERSION);
        }
        return info;
    }

    Contrato.Pagina pedirPagina(long despuesDe, int limite) throws IOException, InterruptedException {
        long inicio = System.nanoTime();
        Contrato.Pagina pagina = conReintentos(() -> {
            ritmo.esperarTurno();
            return modulo.documentos(despuesDe, limite, p.modificadoDesde(), p.adjuntoDespuesDeId());
        });
        Duration latencia = Duration.ofNanos(System.nanoTime() - inicio);
        ritmo.registrar(latencia);
        contadores.sumar("paginas", 1);
        contadores.sumar("ms_listado", latencia.toMillis());
        return pagina;
    }

    /** Entre un elemento y otro: para si se pidió y, cada pocos segundos, anota el avance. */
    void latido() {
        revisarParada();
        anotarAvance(false);
    }

    /** Fija desde dónde empieza y, en el incremental, los filtros. Devuelve el cursor inicial. */
    private long preparar(Contrato.Info info) {
        Instant horaOdoo = Instant.parse(info.hora());
        switch (p.modo()) {
            case Parametros.INICIAL -> {
                if (p.enSeco()) {
                    return 0;
                }
                checkpoint = d.indice().checkpoint(cliente.id()).orElse(null);
                if (checkpoint == null) {
                    // el incremental revisará después todo lo que cambie desde ahora
                    checkpoint = new Checkpoint("inicial", 0, info.ultimoAttachmentId(), horaOdoo);
                    d.indice().guardarCheckpoint(cliente.id(), checkpoint);
                } else if (checkpoint.inicialTerminada()) {
                    throw new IllegalStateException("La carga inicial ya terminó: use el modo incremental");
                }
                // manda el checkpoint, no el cursor de la corrida: puede haber avanzado en otra
                cursor = null;
                return checkpoint.ultimoMoveId();
            }
            case Parametros.INCREMENTAL -> {
                checkpoint = d.indice().checkpoint(cliente.id()).filter(Checkpoint::inicialTerminada)
                        .orElseThrow(() -> new IllegalStateException("Falta terminar la carga inicial"));
                if (p.modificadoDesde() == null) {
                    p = p.conFiltros(checkpoint.marcaDeAgua().minus(d.conf().traslape()),
                            checkpoint.ultimoAttachmentId(), horaOdoo, info.ultimoAttachmentId());
                }
                return 0;
            }
            default -> {
                return 0;
            }
        }
    }

    private boolean acepta(Contrato.Documento documento) {
        return switch (p.modo()) {
            case Parametros.RANGO -> {
                LocalDate fecha = fecha(documento.fechaEmision());
                yield fecha != null && !fecha.isBefore(p.desde()) && !fecha.isAfter(p.hasta());
            }
            case Parametros.DOCUMENTO -> p.codigoGeneracion().strip().equalsIgnoreCase(
                    Objects.requireNonNullElse(documento.codigoGeneracion(), ""));
            default -> true;
        };
    }

    private void terminar() {
        if (p.enSeco()) {
            return;
        }
        if (Parametros.INICIAL.equals(p.modo())) {
            checkpoint = new Checkpoint("incremental", cursor == null ? checkpoint.ultimoMoveId() : cursor,
                    checkpoint.ultimoAttachmentId(), checkpoint.marcaDeAgua());
            d.indice().guardarCheckpoint(cliente.id(), checkpoint);
        } else if (Parametros.INCREMENTAL.equals(p.modo())) {
            // solo una corrida completa mueve la marca: si se cortó, la próxima vuelve a revisar lo mismo
            checkpoint = new Checkpoint("incremental", checkpoint.ultimoMoveId(), p.adjuntoNuevo(), p.marcaNueva());
            d.indice().guardarCheckpoint(cliente.id(), checkpoint);
        }
    }

    private void revisarParada() {
        String pedida = parada.get();
        if ("pausa".equals(pedida)) {
            throw new Parada("PAUSADA", "pausa");
        }
        if ("apagado".equals(pedida)) {
            throw new Parada("DETENIDA", "apagado");
        }
        if (p.respetarVentana() && !ventana.contiene(Instant.now())) {
            throw new Parada("DETENIDA", "fin_de_ventana");
        }
    }

    private void anotarAvance(boolean ahora) {
        long momento = System.nanoTime();
        if (!ahora && momento - ultimoAviso < CADA_CUANTO_ANOTAR.toNanos()) {
            return;
        }
        ultimoAviso = momento;
        if (Parametros.INICIAL.equals(p.modo()) && !p.enSeco() && checkpoint != null && cursor != null
                && !checkpoint.inicialTerminada()) {
            checkpoint = new Checkpoint("inicial", cursor, checkpoint.ultimoAttachmentId(), checkpoint.marcaDeAgua());
            d.indice().guardarCheckpoint(cliente.id(), checkpoint);
        }
        d.indice().anotarAvance(corridaId, cursor, contadores.json(d.json()), d.json().writeValueAsString(p));
    }

    // ------------------------------------------------------------------ en seco

    private void contar(Contrato.Documento documento) {
        contadores.sumar("documentos", 1);
        contadores.sumar("documentos_" + documento.estadoDte(), 1);
        for (Contrato.Adjunto adjunto : documento.adjuntos()) {
            contadores.sumar("archivos", 1);
            contadores.sumar("archivos_" + adjunto.rol(), 1);
            contadores.sumar("bytes", adjunto.tamano() == null ? 0 : adjunto.tamano());
            contadores.sumar("descartados", adjunto.descartados());
        }
        for (Contrato.Anomalia anomalia : documento.anomalias()) {
            contadores.sumar("anomalias", 1);
            contadores.sumar("anomalias_" + anomalia.tipo(), 1);
        }
    }

    // ------------------------------------------------------------------ documento

    private void procesar(Contrato.Documento documento) throws IOException, InterruptedException {
        contadores.sumar("documentos", 1);
        String codigo = vacioANull(documento.codigoGeneracion());
        boolean dePruebas = documento.anomalias().stream().anyMatch(a -> "ambiente_de_pruebas".equals(a.tipo()));
        if (codigo == null || dePruebas || !List.of(PROCESADO, INVALIDADO).contains(documento.estadoDte())) {
            // sin código no hay dónde guardarlo; un DTE de pruebas de Hacienda no es fiscal
            if (codigo != null && !dePruebas) {
                anomalia(null, documento, codigo, null, "estado_desconocido", "api",
                        "Estado " + documento.estadoDte() + ": solo se guardan PROCESADO e INVALIDADO", null);
            }
            anotarAnomaliasDelModulo(null, documento, codigo);
            contadores.sumar("documentos_omitidos", 1);
            return;
        }
        DocumentoIndice indexado = d.tx().execute(estado -> registrarDocumento(documento, codigo));
        anotarAnomaliasDelModulo(indexado == null ? null : indexado.id(), documento, codigo);
        if (indexado == null) {
            contadores.sumar("documentos_omitidos", 1);
            return;
        }
        LocalDate fecha = fecha(documento.fechaEmision());
        for (Contrato.Adjunto adjunto : documento.adjuntos()) {
            procesarArchivo(indexado.id(), documento, codigo, fecha, adjunto);
        }
    }

    /** Crea o pone al día el documento. Devuelve null si el código ya es de otro asiento. */
    private DocumentoIndice registrarDocumento(Contrato.Documento documento, String codigo) {
        Contrato.Receptor receptor = documento.receptor();
        var datos = new Indice.DatosDocumento(codigo, vacioANull(documento.numeroControl()),
                vacioANull(documento.tipoDte()), documento.moveId(), documento.moveName(),
                fecha(documento.fechaEmision()), receptor == null ? null : receptor.documento(),
                receptor == null ? null : receptor.nombre(), documento.montoTotal(), documento.moneda(),
                instante(documento.writeDate()));
        String estado = documento.estadoDte();
        var existente = d.indice().documento(cliente.id(), codigo);
        if (existente.isEmpty()) {
            long id = d.indice().insertarDocumento(cliente.id(), datos, estado);
            contadores.sumar("documentos_nuevos", 1);
            return new DocumentoIndice(id, documento.moveId(), estado);
        }
        DocumentoIndice indexado = existente.get();
        if (indexado.odooMoveId() != documento.moveId()) {
            anomalia(indexado.id(), documento, codigo, null, "codigo_generacion_repetido", "api",
                    "El código ya está guardado para el asiento " + indexado.odooMoveId() + " de Odoo", null);
            return null;
        }
        d.indice().actualizarDocumento(indexado.id(), datos);
        if (!indexado.estado().equals(estado)) {
            if (PROCESADO.equals(indexado.estado())) {
                d.indice().cambiarEstado(indexado.id(), indexado.estado(), estado, corridaId);
                contadores.sumar("invalidados_nuevos", 1);
            } else {
                // un INVALIDADO no vuelve a ser válido ante Hacienda: se deja como estaba
                anomalia(indexado.id(), documento, codigo, null, "estado_retrocede", "api",
                        "Odoo dice " + estado + ", pero ya estaba " + indexado.estado() + "; se deja "
                                + indexado.estado(), null);
            }
        }
        return indexado;
    }

    private void anotarAnomaliasDelModulo(Long documentoId, Contrato.Documento documento, String codigo) {
        List<String> vigentes = new ArrayList<>();
        for (Contrato.Anomalia a : documento.anomalias()) {
            anomalia(documentoId, documento, codigo, a.rol(), a.tipo(), "modulo", a.detalle(), a.attachmentId());
            vigentes.add(a.tipo() + "|" + Objects.requireNonNullElse(a.rol(), ""));
        }
        d.indice().resolverAnomaliasDelModulo(cliente.id(), documento.moveId(), vigentes);
    }

    // ------------------------------------------------------------------ archivo

    private void procesarArchivo(long documentoId, Contrato.Documento documento, String codigo, LocalDate fecha,
                                 Contrato.Adjunto adjunto) throws IOException, InterruptedException {
        Rol rol;
        try {
            rol = Rol.de(adjunto.rol());
        } catch (IllegalArgumentException e) {
            anomalia(documentoId, documento, codigo, adjunto.rol(), "rol_desconocido", "api", e.getMessage(),
                    adjunto.attachmentId());
            return;
        }
        ArchivoIndice vigente = d.indice().archivos(documentoId, rol.codigo()).stream()
                .filter(ArchivoIndice::vigente).findFirst().orElse(null);
        if (vigente != null && adjunto.sha1() != null && adjunto.sha1().equalsIgnoreCase(vigente.odooSha1())
                && enEsteAlmacen(vigente)) {
            // reenvío idéntico, o nada nuevo: no se transfiere ni un byte
            if (!Objects.equals(vigente.odooAttachmentId(), adjunto.attachmentId())) {
                d.indice().anotarOrigen(vigente.id(), adjunto.attachmentId(), adjunto.sha1());
            }
            contadores.sumar("archivos_sin_cambio", 1);
            return;
        }
        if (p.maxArchivos() > 0 && descargadosAhora >= p.maxArchivos()) {
            throw new Parada("DETENIDA", "limite_de_archivos");
        }

        Path temporal = d.almacen().archivoTemporal();
        try {
            ClienteModulo.Descarga descarga;
            try {
                descarga = conReintentos(() -> {
                    ritmo.esperarTurno();
                    long inicio = System.nanoTime();
                    ClienteModulo.Descarga bajada = modulo.descargar(adjunto.ruta(), temporal);
                    ritmo.registrar(Duration.ofNanos(System.nanoTime() - inicio));
                    return bajada;
                });
            } catch (ModuloException e) {
                if (e.estado() != 404) {
                    throw e;
                }
                // se fue del filestore, o cambió entre el listado y la descarga
                anomalia(documentoId, documento, codigo, rol.codigo(),
                        e.codigo() == null ? "no_encontrado" : e.codigo(), "api", e.getMessage(),
                        adjunto.attachmentId());
                return;
            }
            descargadosAhora++;
            contadores.sumar("archivos_descargados", 1);
            contadores.sumar("bytes_descargados", descarga.tamano());

            String problema = revisar(adjunto, descarga, rol);
            if (problema != null) {
                anomalia(documentoId, documento, codigo, rol.codigo(), problema.substring(0, problema.indexOf(':')),
                        "api", problema.substring(problema.indexOf(':') + 2), adjunto.attachmentId());
                return;
            }
            String ruta = RutaLogica.de(cliente.codigo(), fecha, documento.tipoDte(), codigo, rol);
            AlmacenDocumentos.Guardado guardado = d.almacen().guardar(ruta, temporal, descarga.sha256());
            d.tx().executeWithoutResult(estado -> registrarArchivo(
                    documentoId, documento, rol, adjunto, descarga, guardado));
            guardarRelaciones(documentoId, rol.codigo(), guardado.ruta());
        } finally {
            Files.deleteIfExists(temporal);
        }
    }

    /** Con S3, un archivo que solo está en disco o en otro bucket todavía falta en este. */
    private boolean enEsteAlmacen(ArchivoIndice archivo) {
        String bucket = d.almacen().deposito();
        return bucket == null || d.indice().tieneCopia(archivo.id(), bucket);
    }

    /**
     * Lee del JSON guardado en {@code ruta} las relaciones del documento y reemplaza las que venían de ese mismo
     * archivo. Solo para dte_json e invalidacion_json; un JSON ilegible queda como anomalía y no detiene nada.
     */
    void guardarRelaciones(long documentoId, String rol, String ruta) {
        boolean esEvento = Rol.INVALIDACION_JSON.codigo().equals(rol);
        if (!esEvento && !Rol.DTE_JSON.codigo().equals(rol)) {
            return;
        }
        Relaciones.Extraidas extraidas;
        try (InputStream contenido = d.almacen().abrir(ruta)) {
            JsonNode json = d.json().readTree(contenido);
            extraidas = esEvento ? Relaciones.deInvalidacion(json) : Relaciones.deDte(json);
        } catch (IOException | JacksonException e) {
            contadores.sumar("relaciones_ilegibles", 1);
            log.warn("Corrida {} ({}): no se pudieron leer las relaciones de {}: {}", corridaId, cliente.codigo(),
                    ruta, e.getMessage());
            return;
        }
        d.tx().executeWithoutResult(estado -> d.indice().reemplazarRelaciones(cliente.id(), documentoId, rol,
                extraidas));
    }

    /** "tipo: detalle" si el archivo no es el que Odoo anunció. */
    private static String revisar(Contrato.Adjunto adjunto, ClienteModulo.Descarga descarga, Rol rol) {
        if (adjunto.sha1() != null && !adjunto.sha1().equalsIgnoreCase(descarga.sha1())) {
            return "sha1_no_coincide: el listado anunció " + adjunto.sha1() + " y llegó " + descarga.sha1();
        }
        if (descarga.sha1Cabecera() != null && !descarga.sha1Cabecera().equalsIgnoreCase(descarga.sha1())) {
            return "sha1_no_coincide: la cabecera dice " + descarga.sha1Cabecera() + " y llegó " + descarga.sha1();
        }
        if (adjunto.tamano() != null && adjunto.tamano() != descarga.tamano()) {
            return "tamano_no_coincide: el listado anunció " + adjunto.tamano() + " bytes y llegaron "
                    + descarga.tamano();
        }
        if (descarga.tamano() == 0) {
            return "archivo_vacio: llegaron 0 bytes";
        }
        if (rol.esPdf() && !descarga.esPdf()) {
            return "no_es_pdf: el contenido no empieza con %PDF-";
        }
        return null;
    }

    private void registrarArchivo(long documentoId, Contrato.Documento documento, Rol rol, Contrato.Adjunto adjunto,
                                  ClienteModulo.Descarga descarga, AlmacenDocumentos.Guardado guardado) {
        List<ArchivoIndice> versiones = d.indice().archivos(documentoId, rol.codigo());
        ArchivoIndice mismo = null;
        int ultima = 0;
        for (ArchivoIndice version : versiones) {
            ultima = Math.max(ultima, version.version());
            if (version.sha256().equals(descarga.sha256())) {
                mismo = version;
            } else if (version.vigente()) {
                // el almacén ya la movió a _versiones/ si estaba en la misma ruta
                d.indice().retirarVigente(version.id(), version.ruta().equals(guardado.ruta())
                        ? d.almacen().rutaDeVersion(guardado.ruta(), version.sha256()) : version.ruta());
            }
        }
        long archivoId;
        if (mismo != null) {
            archivoId = mismo.id();
            // ya se había guardado ese contenido: vuelve a ser el vigente, sin versión nueva
            d.indice().restituirVigente(mismo.id(), guardado.ruta(), adjunto.attachmentId(), adjunto.sha1());
            contadores.sumar("archivos_sin_cambio", 1);
        } else {
            archivoId = d.indice().insertarArchivo(new Indice.NuevoArchivo(documentoId, rol.codigo(), ultima + 1,
                    descarga.sha256(), descarga.tamano(), guardado.ruta(),
                    adjunto.attachmentId(), adjunto.sha1(), adjunto.nombre(), instante(adjunto.creado()), corridaId));
            contadores.sumar("archivos_guardados", 1);
            if (ultima > 0) {
                contadores.sumar("versiones_nuevas", 1);
            }
        }
        if (guardado.versionId() != null) {
            d.indice().anotarCopia(archivoId, d.almacen().deposito(), guardado.versionId());
        }
        d.indice().resolverAnomaliasDeArchivo(cliente.id(), documento.moveId(), rol.codigo());
    }

    // ------------------------------------------------------------------ utilidades

    private void anomalia(Long documentoId, Contrato.Documento documento, String codigo, String rol, String tipo,
                          String origen, String detalle, Long attachmentId) {
        d.indice().anotarAnomalia(new Indice.NuevaAnomalia(cliente.id(), documentoId, documento.moveId(), codigo,
                rol, tipo, origen, detalle, attachmentId, corridaId));
        contadores.sumar("anomalias", 1);
        contadores.sumar("anomalias_" + tipo, 1);
    }

    /**
     * Reintenta si Odoo pide esperar (429 o 503: espera lo que pide y baja el ritmo) o si falla la red. Cualquier otro
     * error del módulo sale de inmediato.
     */
    private <T> T conReintentos(Llamada<T> llamada) throws IOException, InterruptedException {
        for (int intento = 1; ; intento++) {
            try {
                return llamada.hacer();
            } catch (ModuloException e) {
                if (!e.ocupado() || intento > d.conf().reintentos() * 2) {
                    throw e;
                }
                contadores.sumar("esperas_odoo_ocupado", 1);
                log.info("Corrida {} ({}): Odoo pide esperar {} s; el ritmo baja a {}/s", corridaId,
                        cliente.codigo(), e.esperar().toSeconds(), ritmo.actual() / 2);
                ritmo.esperarYBajar(e.esperar());
                revisarParada();
            } catch (IOException e) {
                if (intento > d.conf().reintentos()) {
                    throw new IOException("Sin respuesta de Odoo tras " + intento + " intentos: " + e.getMessage(), e);
                }
                contadores.sumar("reintentos_de_red", 1);
                Thread.sleep(Duration.ofSeconds(1L << intento));
                revisarParada();
            }
        }
    }

    private static String vacioANull(String texto) {
        return texto == null || texto.isBlank() ? null : texto.strip();
    }

    private static LocalDate fecha(String texto) {
        try {
            return texto == null ? null : LocalDate.parse(texto);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static Instant instante(String texto) {
        try {
            return texto == null ? null : Instant.parse(texto);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
