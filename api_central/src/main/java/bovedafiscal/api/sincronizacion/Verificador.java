package bovedafiscal.api.sincronizacion;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import bovedafiscal.api.almacen.AlmacenDocumentos;
import bovedafiscal.api.almacen.Hashes;
import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.indice.Indice.ArchivoIndice;
import bovedafiscal.api.indice.Indice.Checkpoint;
import bovedafiscal.api.modulo.Contrato;
import tools.jackson.databind.JsonNode;

/**
 * El modo verificar. Compara tres cosas y anota cada diferencia, sin corregir nada:
 * <ol>
 * <li>cada archivo del índice, incluidas las versiones anteriores, está en el almacén con el mismo SHA-256;</li>
 * <li>cada archivo del almacén está en el índice;</li>
 * <li>cada documento de Odoo está en el índice con el mismo estado y los mismos archivos, y al revés.</li>
 * </ol>
 * Lo que cambió en Odoo después de la última sincronización cuenta como pendiente, no como diferencia. Lo que la
 * sincronización no guardó a propósito y ya está en anomalías cuenta como explicado.
 */
final class Verificador {

    private static final Logger log = LoggerFactory.getLogger(Verificador.class);
    private static final int LOTE = 500;
    /** Filas guardadas por tipo; los contadores sí llevan el total. */
    private static final int MAXIMO_POR_TIPO = 1000;

    private final Sincronizador corrida;
    private final Indice indice;
    private final AlmacenDocumentos almacen;
    private final Indice.ClienteRegistrado cliente;
    private final long corridaId;
    private final Contadores contadores;

    Verificador(Sincronizador corrida, Indice indice, AlmacenDocumentos almacen, Indice.ClienteRegistrado cliente,
                long corridaId, Contadores contadores) {
        this.corrida = corrida;
        this.indice = indice;
        this.almacen = almacen;
        this.cliente = cliente;
        this.corridaId = corridaId;
        this.contadores = contadores;
    }

    /** Devuelve el motivo con que termina la corrida. Al reanudar empieza de cero: lo ya revisado pudo cambiar. */
    String verificar() throws IOException, InterruptedException {
        contadores.limpiar();
        indice.borrarDiferencias(corridaId);
        // el almacén primero: si Odoo no responde, esa parte del reporte ya quedó
        revisarArchivosDelIndice();
        buscarArchivosSinIndice();
        compararConOdoo();
        contadores.sumar("anomalias_abiertas", indice.anomaliasAbiertas(cliente.id()));
        if (contadores.valor("diferencias") > 0) {
            return "con_diferencias";
        }
        return contadores.valor("documentos_pendientes") > 0 ? "solo_pendientes" : "sin_diferencias";
    }

    // ------------------------------------------------------------------ almacén

    private void revisarArchivosDelIndice() {
        long despuesDe = 0;
        while (true) {
            List<Indice.ArchivoPorVerificar> lote = 
                    indice.archivosPorVerificar(cliente.id(), almacen.deposito(), despuesDe, LOTE);
            for (Indice.ArchivoPorVerificar archivo : lote) {
                corrida.latido();
                revisar(archivo);
                despuesDe = archivo.id();
            }
            if (lote.size() < LOTE) {
                return;
            }
        }
    }

    private void revisar(Indice.ArchivoPorVerificar a) {
        contadores.sumar("archivos_verificados", 1);
        contadores.sumar("bytes_verificados", a.tamano());
        String tipo;
        String detalle;
        if (!almacen.existe(a.ruta(), a.versionId())) {
            tipo = "archivo_ausente";
            detalle = "Está en el índice, pero no en el almacén";
        } else {
            try (InputStream contenido = almacen.abrir(a.ruta(), a.versionId())) {
                String sha256 = Hashes.sha256(contenido);
                if (sha256.equals(a.sha256())) {
                    return;
                }
                tipo = "sha256_distinto";
                detalle = "El índice dice " + a.sha256() + " y el archivo da " + sha256;
            } catch (IOException e) {
                tipo = "archivo_ilegible";
                detalle = "No se pudo leer: " + e;
            }
        }
        diferencia(tipo, a.odooMoveId(), a.codigoGeneracion(), a.rol(), a.ruta(), detalle);
    }

    private void buscarArchivosSinIndice() throws IOException {
        try (Stream<String> rutas = almacen.listar(cliente.codigo())) {
            Iterator<String> todas = rutas.iterator();
            List<String> lote = new ArrayList<>(LOTE);
            while (todas.hasNext()) {
                corrida.latido();
                lote.add(todas.next());
                contadores.sumar("archivos_en_almacen", 1);
                if (lote.size() == LOTE || !todas.hasNext()) {
                    Set<String> conocidas = indice.rutasConocidas(lote);
                    for (String ruta : lote) {
                        if (!conocidas.contains(ruta)) {
                            diferencia("archivo_sin_indice", null, null, null, ruta,
                                    "Está en el almacén, pero no en el índice");
                        }
                    }
                    lote.clear();
                }
            }
        }
    }

    // ------------------------------------------------------------------ Odoo

    private void compararConOdoo() throws IOException, InterruptedException {
        Checkpoint checkpoint = indice.checkpoint(cliente.id()).orElse(null);
        Contrato.Info antes = corrida.pedirInfo();
        Map<String, Long> listados = new TreeMap<>();
        Long despuesDe = 0L;
        while (despuesDe != null) {
            Contrato.Pagina pagina = corrida.pedirPagina(despuesDe, cliente.tamanoLote());
            Long siguiente = pagina.siguienteDespuesDeId();
            compararPagina(pagina, despuesDe, siguiente == null ? Long.MAX_VALUE : siguiente, checkpoint, listados);
            despuesDe = siguiente;
        }
        compararConteos(listados, conteos(antes), conteos(corrida.pedirInfo()));
    }

    /** Los documentos de Odoo con id en ({@code desde}, {@code hasta}] contra los del índice en ese mismo tramo. */
    private void compararPagina(Contrato.Pagina pagina, long desde, long hasta, Checkpoint checkpoint,
                                Map<String, Long> listados) {
        List<Indice.DocumentoPorVerificar> indexados = indice.documentosEntre(cliente.id(), desde, hasta);
        Map<String, Indice.DocumentoPorVerificar> porClave = indexados.stream()
                .collect(Collectors.toMap(d -> clave(d.odooMoveId(), d.codigoGeneracion()), d -> d));
        Map<Long, List<ArchivoIndice>> vigentes = indice.vigentesEntre(cliente.id(), desde, hasta);
        Set<String> anomalias = indice.anomaliasAbiertasEntre(cliente.id(), desde, hasta);
        Set<Long> encontrados = new HashSet<>();

        for (Contrato.Documento documento : pagina.documentos()) {
            corrida.latido();
            contadores.sumar("documentos_en_odoo", 1);
            String fecha = documento.fechaEmision();
            String mes = fecha == null || fecha.isBlank() ? "sin_fecha" : fecha.substring(0, Math.min(7, fecha.length()));
            listados.merge(mes + " " + documento.estadoDte(), 1L, Long::sum);

            String codigo = documento.codigoGeneracion() == null ? "" : documento.codigoGeneracion().strip();
            var indexado = porClave.get(clave(documento.moveId(), codigo));
            if (indexado != null) {
                encontrados.add(indexado.id());
            }
            comparar(documento, codigo, indexado,
                    indexado == null ? List.of() : vigentes.getOrDefault(indexado.id(), List.of()),
                    anomalias, pendiente(documento, checkpoint));
        }
        for (Indice.DocumentoPorVerificar d : indexados) {
            if (!encontrados.contains(d.id())) {
                diferencia("documento_no_esta_en_odoo", d.odooMoveId(), d.codigoGeneracion(), null, null,
                        "Está en el índice como " + d.estado() + ", pero Odoo ya no lo lista con ese código");
            }
        }
    }

    private void comparar(Contrato.Documento documento, String codigo, Indice.DocumentoPorVerificar indexado,
                          List<ArchivoIndice> vigentes, Set<String> anomalias, boolean pendiente) {
        long move = documento.moveId();
        if (indexado == null) {
            boolean omitido = codigo.isEmpty()
                    || documento.anomalias().stream().anyMatch(a -> "ambiente_de_pruebas".equals(a.tipo()))
                    || anomalias.contains(Indice.claveAnomalia(move, "codigo_generacion_repetido", ""))
                    || anomalias.contains(Indice.claveAnomalia(move, "estado_desconocido", ""));
            if (omitido) {
                contadores.sumar("explicadas", 1);
            } else if (pendiente) {
                contadores.sumar("documentos_pendientes", 1);
            } else {
                diferencia("documento_faltante", move, codigo, null, null,
                        "Odoo lo tiene como " + documento.estadoDte() + " y no está en el índice");
            }
            return;
        }

        boolean cambio = false;
        if (!indexado.estado().equals(documento.estadoDte())) {
            if (anomalias.contains(Indice.claveAnomalia(move, "estado_retrocede", ""))) {
                contadores.sumar("explicadas", 1);
            } else if (pendiente) {
                cambio = true;
            } else {
                diferencia("estado_distinto", move, codigo, null, null,
                        "Odoo dice " + documento.estadoDte() + " y el índice " + indexado.estado());
            }
        }
        for (Contrato.Adjunto adjunto : documento.adjuntos()) {
            ArchivoIndice vigente = vigentes.stream().filter(a -> a.rol().equals(adjunto.rol())).findFirst()
                    .orElse(null);
            if (vigente != null && (adjunto.sha1() == null || adjunto.sha1().equalsIgnoreCase(vigente.odooSha1()))) {
                continue;
            }
            if (anomalias.contains(Indice.claveAnomaliaDeDescarga(move, adjunto.rol()))) {
                contadores.sumar("explicadas", 1);
            } else if (pendiente) {
                cambio = true;
            } else if (vigente == null) {
                diferencia("archivo_faltante", move, codigo, adjunto.rol(), null,
                        "Odoo lo tiene (" + adjunto.nombre() + ") y no está en el índice");
            } else {
                diferencia("archivo_desactualizado", move, codigo, adjunto.rol(), vigente.ruta(),
                        "Odoo tiene el SHA-1 " + adjunto.sha1() + " y se guardó el " + vigente.odooSha1());
            }
        }
        if (cambio) {
            contadores.sumar("documentos_pendientes", 1);
        }
    }

    /** Si la próxima sincronización todavía lo va a revisar: es nuevo o cambió después de la última. */
    private static boolean pendiente(Contrato.Documento documento, Checkpoint checkpoint) {
        if (checkpoint == null || !checkpoint.inicialTerminada() && documento.moveId() > checkpoint.ultimoMoveId()) {
            return true;
        }
        if (documento.adjuntos().stream().anyMatch(
                a -> a.attachmentId() != null && a.attachmentId() > checkpoint.ultimoAttachmentId())) {
            return true;
        }
        try {
            return documento.writeDate() != null
                    && !Instant.parse(documento.writeDate()).isBefore(checkpoint.marcaDeAgua());
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * El listado contra los conteos por mes y estado de {@code /info}, que salen de otra consulta. Como Odoo sigue
     * en uso, vale cualquier cantidad entre la de antes y la de después de listar.
     */
    private void compararConteos(Map<String, Long> listados, Map<String, Long> antes, Map<String, Long> despues) {
        Set<String> claves = new TreeSet<>(listados.keySet());
        claves.addAll(antes.keySet());
        claves.addAll(despues.keySet());
        for (String clave : claves) {
            long listado = listados.getOrDefault(clave, 0L);
            long a = antes.getOrDefault(clave, 0L);
            long b = despues.getOrDefault(clave, 0L);
            if (listado < Math.min(a, b) || listado > Math.max(a, b)) {
                diferencia("conteo_no_cuadra", null, null, null, null,
                        clave + ": /info cuenta " + b + " y el listado trajo " + listado);
            }
        }
    }

    /** "2026-11 PROCESADO" -> cantidad. */
    private static Map<String, Long> conteos(Contrato.Info info) {
        Map<String, Long> conteos = new TreeMap<>();
        if (info.conteos() != null) {
            for (Map.Entry<String, JsonNode> mes : info.conteos().path("por_mes").properties()) {
                for (Map.Entry<String, JsonNode> estado : mes.getValue().properties()) {
                    conteos.put(mes.getKey() + " " + estado.getKey(), estado.getValue().asLong());
                }
            }
        }
        return conteos;
    }

    // ------------------------------------------------------------------ utilidades

    private void diferencia(String tipo, Long moveId, String codigo, String rol, String ruta, String detalle) {
        contadores.sumar("diferencias", 1);
        contadores.sumar("diferencias_" + tipo, 1);
        if (contadores.valor("diferencias_" + tipo) > MAXIMO_POR_TIPO) {
            return;
        }
        indice.anotarDiferencia(corridaId, tipo, moveId, codigo, rol, ruta, detalle);
        log.warn("Corrida {} ({}): {} asiento={} código={} rol={} ruta={}: {}", corridaId, cliente.codigo(), tipo,
                moveId, codigo, rol, ruta, detalle);
    }

    private static String clave(long moveId, String codigo) {
        return moveId + "|" + codigo;
    }
}
