package bovedafiscal.api;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.json.JsonMapper;

/**
 * Un Odoo con el módulo boveda_fiscal, en memoria: responde el contrato v1 igual que el módulo real (mismos campos,
 * mismos errores) y deja simular reenvíos, PDF corregidos, invalidaciones y fallas.
 */
final class ModuloFalso implements AutoCloseable {

    static final String LLAVE = "llave-de-prueba";

    final class Doc {
        final long moveId;
        String codigo;
        String control;
        String tipo = "01";
        String estado = "PROCESADO";
        String fecha = "2026-11-15";
        Instant writeDate = hora;
        /** documentoRelacionado del JSON, tal cual; null si no tiene. */
        String relacionados;
        /** codigoGeneracionR del evento de invalidación. */
        String reemplazo;
        final Map<String, Archivo> archivos = new LinkedHashMap<>();
        final List<Map<String, Object>> anomalias = new ArrayList<>();

        Doc(long moveId) {
            this.moveId = moveId;
            this.codigo = "%08X-0000-4000-8000-%012d".formatted(moveId, moveId);
            this.control = "DTE-01-M001P001-%015d".formatted(moveId);
        }

        Archivo archivo(String rol) {
            return archivos.get(rol);
        }
    }

    static final class Archivo {
        final Long id;
        final byte[] contenido;
        final Instant creado;
        /** No está en el filestore: 404 archivo_faltante. */
        boolean faltante;
        /** Entrega otros bytes que los anunciados. */
        boolean corrupto;

        Archivo(Long id, byte[] contenido, Instant creado) {
            this.id = id;
            this.contenido = contenido;
            this.creado = creado;
        }
    }

    private final HttpServer servidor;
    private final JsonMapper json = JsonMapper.builder().build();
    private final TreeMap<Long, Doc> docs = new TreeMap<>();
    private final AtomicLong adjuntos = new AtomicLong(1000);
    final List<String> peticiones = new CopyOnWriteArrayList<>();
    final AtomicInteger ocupado = new AtomicInteger();
    volatile Duration demora = Duration.ZERO;
    volatile String llave = LLAVE;
    /** Documentos que /info cuenta y el listado no trae. */
    volatile int sinContar;
    volatile Instant hora = Instant.parse("2026-12-01T03:00:00Z");

    ModuloFalso() throws IOException {
        servidor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servidor.createContext("/boveda/v1/", this::atender);
        servidor.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        servidor.start();
    }

    String url() {
        return "http://127.0.0.1:" + servidor.getAddress().getPort();
    }

    synchronized void reiniciar() {
        docs.clear();
        adjuntos.set(1000);
        peticiones.clear();
        ocupado.set(0);
        demora = Duration.ZERO;
        llave = LLAVE;
        sinContar = 0;
        hora = Instant.parse("2026-12-01T03:00:00Z");
    }

    /** Pasa el tiempo de Odoo. */
    synchronized void avanzar(Duration duracion) {
        hora = hora.plus(duracion);
    }

    /** Un DTE procesado con su JSON y su PDF. */
    synchronized Doc agregar(long moveId) {
        Doc doc = new Doc(moveId);
        doc.archivos.put("dte_json", nuevo(jsonDte(doc)));
        doc.archivos.put("dte_pdf", nuevo(pdf("DTE " + doc.control)));
        docs.put(moveId, doc);
        return doc;
    }

    synchronized void invalidar(Doc doc) {
        doc.estado = "INVALIDADO";
        doc.writeDate = hora;
        String evento = "{\"identificacion\": {\"codigoGeneracion\": \"EV-" + doc.codigo + "\"}, "
                + "\"documento\": {\"codigoGeneracion\": \"" + doc.codigo + "\", \"codigoGeneracionR\": "
                + (doc.reemplazo == null ? "null" : "\"" + doc.reemplazo + "\"") + "}, \"selloRecibido\": \"SELLO-INV\"}";
        doc.archivos.put("invalidacion_json", new Archivo(null, evento.getBytes(StandardCharsets.UTF_8), hora));
        doc.archivos.put("invalidacion_pdf", nuevo(pdf("INVALIDADO " + doc.control)));
    }

    /** El mismo PDF, reenviado por correo: otro adjunto, mismos bytes. */
    synchronized void reenviar(Doc doc, String rol) {
        doc.archivos.put(rol, nuevo(doc.archivos.get(rol).contenido));
    }

    /** Un PDF distinto para el mismo documento, sin cambiar write_date. */
    synchronized void corregirPdf(Doc doc) {
        doc.archivos.put("dte_pdf", nuevo(pdf("DTE corregido " + doc.control + " " + adjuntos.get())));
    }

    /** Odoo deja de listarlo: se borró o cambió a un estado que no se guarda. */
    synchronized void quitar(Doc doc) {
        docs.remove(doc.moveId);
    }

    /** Convierte {@code nota} en una nota de crédito que cita a {@code facturas} (en minúsculas, como puede venir). */
    synchronized void notaDeCredito(Doc nota, Doc... facturas) {
        nota.tipo = "05";
        StringBuilder lista = new StringBuilder("[");
        for (Doc factura : facturas) {
            lista.append(lista.length() > 1 ? ", " : "").append("{\"tipoDocumento\": \"03\", \"tipoGeneracion\": 2, ")
                    .append("\"numeroDocumento\": \"").append(factura.codigo.toLowerCase())
                    .append("\", \"fechaEmision\": \"").append(factura.fecha).append("\"}");
        }
        nota.relacionados = lista.append("]").toString();
        nota.writeDate = hora;
        nota.archivos.put("dte_json", nuevo(jsonDte(nota)));
    }

    synchronized long ultimoAdjunto() {
        return adjuntos.get();
    }

    long descargas() {
        return peticiones.stream().filter(p -> p.contains("/adjuntos/") || p.endsWith("/invalidacion")).count();
    }

    private Archivo nuevo(byte[] contenido) {
        return new Archivo(adjuntos.incrementAndGet(), contenido, hora);
    }

    private static byte[] jsonDte(Doc doc) {
        return ("{\"identificacion\": {\"codigoGeneracion\": \"" + doc.codigo + "\", \"numeroControl\": \""
                + doc.control + "\", \"tipoDte\": \"" + doc.tipo + "\", \"fecEmi\": \"" + doc.fecha
                + "\", \"ambiente\": \"01\"}, \"documentoRelacionado\": " + doc.relacionados
                + ", \"selloRecibido\": \"SELLO\"}").getBytes(StandardCharsets.UTF_8);
    }

    static byte[] pdf(String texto) {
        return ("%PDF-1.4\n% " + texto + "\n%%EOF\n").getBytes(StandardCharsets.UTF_8);
    }

    static String sha1(byte[] contenido) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(contenido));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ HTTP

    private void atender(HttpExchange intercambio) throws IOException {
        try (intercambio) {
            String ruta = intercambio.getRequestURI().getPath();
            String consulta = intercambio.getRequestURI().getRawQuery();
            peticiones.add(ruta + (consulta == null ? "" : "?" + consulta));
            if (!demora.isZero()) {
                Thread.sleep(demora);
            }
            if (!("Bearer " + llave).equals(intercambio.getRequestHeaders().getFirst("Authorization"))) {
                error(intercambio, 401, "no_autorizado", "Llave de API ausente o incorrecta");
                return;
            }
            if (ocupado.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                intercambio.getResponseHeaders().add("Retry-After", "1");
                error(intercambio, 503, "ocupado", "La base de datos tardó demasiado");
                return;
            }
            synchronized (this) {
                if (ruta.equals("/boveda/v1/info")) {
                    enviarJson(intercambio, info());
                } else if (ruta.equals("/boveda/v1/documentos")) {
                    enviarJson(intercambio, documentos(parametros(consulta)));
                } else if (ruta.matches("/boveda/v1/adjuntos/\\d+")) {
                    archivo(intercambio, Long.parseLong(ruta.substring(ruta.lastIndexOf('/') + 1)));
                } else if (ruta.matches("/boveda/v1/documentos/\\d+/invalidacion")) {
                    Doc doc = docs.get(Long.parseLong(ruta.split("/")[4]));
                    Archivo evento = doc == null ? null : doc.archivo("invalidacion_json");
                    if (evento == null) {
                        error(intercambio, 404, "no_encontrado", "El documento no tiene un evento de invalidación");
                    } else {
                        enviarArchivo(intercambio, evento);
                    }
                } else {
                    error(intercambio, 404, "no_encontrado", "ruta desconocida");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Map<String, Object> info() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("contrato", "v1");
        info.put("modulo", "19.0.1.1.0");
        info.put("odoo", "19.0");
        info.put("base", "prueba");
        info.put("hora", hora.toString());
        info.put("ultimo_move_id", docs.isEmpty() ? 0 : docs.lastKey());
        info.put("ultimo_attachment_id", adjuntos.get());
        info.put("configuracion", Map.of());
        Map<String, Map<String, Integer>> porMes = new TreeMap<>();
        docs.values().forEach(d -> porMes.computeIfAbsent(d.fecha.substring(0, 7),
                mes -> new TreeMap<>(Map.of("PROCESADO", 0, "INVALIDADO", 0))).merge(d.estado, 1, Integer::sum));
        if (sinContar > 0) {
            porMes.values().iterator().next().merge("PROCESADO", sinContar, Integer::sum);
        }
        info.put("conteos", Map.of("por_mes", porMes));
        return info;
    }

    private Map<String, Object> documentos(Map<String, String> p) {
        long despues = Long.parseLong(p.getOrDefault("despues_de_id", "0"));
        int limite = Integer.parseInt(p.getOrDefault("limite", "200"));
        Instant desde = p.containsKey("modificado_desde") ? Instant.parse(p.get("modificado_desde")) : null;
        Long adjunto = p.containsKey("adjunto_despues_de_id") ? Long.parseLong(p.get("adjunto_despues_de_id")) : null;
        List<Doc> filas = docs.tailMap(despues, false).values().stream()
                .filter(d -> desde == null && adjunto == null
                        || desde != null && !d.writeDate.isBefore(desde)
                        || adjunto != null && d.archivos.values().stream().anyMatch(a -> a.id != null && a.id > adjunto))
                .limit(limite + 1L).toList();
        boolean hayMas = filas.size() > limite;
        filas = filas.subList(0, Math.min(limite, filas.size()));
        Map<String, Object> pagina = new LinkedHashMap<>();
        pagina.put("documentos", filas.stream().map(this::documento).toList());
        pagina.put("siguiente_despues_de_id", hayMas ? filas.getLast().moveId : null);
        return pagina;
    }

    private Map<String, Object> documento(Doc d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("move_id", d.moveId);
        m.put("move_name", "FAC/%05d".formatted(d.moveId));
        m.put("codigo_generacion", d.codigo);
        m.put("numero_control", d.control);
        m.put("tipo_dte", d.tipo);
        m.put("estado_dte", d.estado);
        m.put("fecha_emision", d.fecha);
        m.put("receptor", Map.of("documento", "0614-020202-102-2", "nombre", "Peña & Hijos"));
        m.put("monto_total", "113.00");
        m.put("moneda", "USD");
        m.put("write_date", d.writeDate.toString());
        List<Map<String, Object>> adjuntos = new ArrayList<>();
        d.archivos.forEach((rol, a) -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("rol", rol);
            x.put("attachment_id", a.id);
            x.put("ruta", a.id == null ? "/boveda/v1/documentos/" + d.moveId + "/invalidacion"
                    : "/boveda/v1/adjuntos/" + a.id);
            x.put("nombre", d.control + (rol.startsWith("invalidacion") ? ".invalidacion" : "")
                    + (rol.endsWith("pdf") ? ".pdf" : ".json"));
            x.put("campo", null);
            x.put("sha1", sha1(a.contenido));
            x.put("tamano", a.contenido.length);
            x.put("creado", a.creado.toString());
            x.put("descartados", 0);
            adjuntos.add(x);
        });
        m.put("adjuntos", adjuntos);
        m.put("anomalias", d.anomalias);
        return m;
    }

    private void archivo(HttpExchange intercambio, long id) throws IOException {
        for (Doc doc : docs.values()) {
            for (Archivo a : doc.archivos.values()) {
                if (a.id != null && a.id == id) {
                    if (a.faltante) {
                        error(intercambio, 404, "archivo_faltante", "El archivo no está en el filestore");
                    } else {
                        enviarArchivo(intercambio, a);
                    }
                    return;
                }
            }
        }
        error(intercambio, 404, "no_encontrado", "No es el JSON ni el PDF de un documento permitido");
    }

    private void enviarArchivo(HttpExchange intercambio, Archivo a) throws IOException {
        byte[] bytes = a.contenido;
        if (a.corrupto) {
            bytes = bytes.clone();
            bytes[bytes.length - 2] ^= 1;
        }
        intercambio.getResponseHeaders().add("X-Odoo-Checksum-Sha1", sha1(a.contenido));
        intercambio.sendResponseHeaders(200, bytes.length);
        try (OutputStream salida = intercambio.getResponseBody()) {
            salida.write(bytes);
        }
    }

    private void enviarJson(HttpExchange intercambio, Object cuerpo) throws IOException {
        byte[] bytes = json.writeValueAsBytes(cuerpo);
        intercambio.getResponseHeaders().add("Content-Type", "application/json");
        intercambio.sendResponseHeaders(200, bytes.length);
        try (OutputStream salida = intercambio.getResponseBody()) {
            salida.write(bytes);
        }
    }

    private void error(HttpExchange intercambio, int estado, String codigo, String mensaje) throws IOException {
        byte[] bytes = json.writeValueAsBytes(Map.of("error", codigo, "mensaje", mensaje));
        intercambio.getResponseHeaders().add("Content-Type", "application/json");
        intercambio.sendResponseHeaders(estado, bytes.length);
        try (OutputStream salida = intercambio.getResponseBody()) {
            salida.write(bytes);
        }
    }

    private static Map<String, String> parametros(String consulta) {
        Map<String, String> p = new LinkedHashMap<>();
        if (consulta != null) {
            for (String par : consulta.split("&")) {
                String[] kv = par.split("=", 2);
                p.put(kv[0], kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            }
        }
        return p;
    }

    @Override
    public void close() {
        servidor.stop(0);
    }
}
