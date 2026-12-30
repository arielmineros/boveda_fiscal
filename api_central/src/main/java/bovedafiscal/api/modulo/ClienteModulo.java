package bovedafiscal.api.modulo;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.regex.Pattern;

import bovedafiscal.api.almacen.Hashes;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Habla con el módulo {@code boveda_fiscal} de un Odoo. Solo hace GET; una instancia por corrida. */
public class ClienteModulo {

    /** Lo que se puede pedir de la {@code ruta} que trae un adjunto: nada fuera de /boveda/v1. */
    private static final Pattern RUTA_PERMITIDA = Pattern.compile("/boveda/v1/[A-Za-z0-9_/-]+");
    private static final Duration ESPERA_POR_DEFECTO = Duration.ofSeconds(60);

    private final String base;
    private final String llave;
    private final HttpClient http;
    private final JsonMapper json;
    private final Duration tiempoDeEspera;

    public ClienteModulo(String urlBase, String llave, HttpClient http, JsonMapper json, Duration tiempoDeEspera) {
        this.base = urlBase.replaceAll("/+$", "");
        this.llave = llave;
        this.http = http;
        this.json = json;
        this.tiempoDeEspera = tiempoDeEspera;
    }

    public Contrato.Info info() throws IOException, InterruptedException {
        return leer("/boveda/v1/info", Contrato.Info.class);
    }

    /** Una página del listado. Con los dos filtros, el módulo devuelve los documentos que cumplen cualquiera. */
    public Contrato.Pagina documentos(long despuesDeId, int limite, Instant modificadoDesde, Long adjuntoDespuesDeId)
            throws IOException, InterruptedException {
        StringBuilder ruta = new StringBuilder("/boveda/v1/documentos?despues_de_id=").append(despuesDeId)
                .append("&limite=").append(limite);
        if (modificadoDesde != null) {
            ruta.append("&modificado_desde=").append(URLEncoder.encode(
                    modificadoDesde.truncatedTo(ChronoUnit.SECONDS).toString(), StandardCharsets.UTF_8));
        }
        if (adjuntoDespuesDeId != null) {
            ruta.append("&adjunto_despues_de_id=").append(adjuntoDespuesDeId);
        }
        return leer(ruta.toString(), Contrato.Pagina.class);
    }

    /**
     * Baja un archivo a {@code destino} sin cargarlo en memoria, calculando SHA-1 y SHA-256 al vuelo.
     *
     * @param ruta la {@code ruta} del adjunto en el listado
     */
    public Descarga descargar(String ruta, Path destino) throws IOException, InterruptedException {
        if (ruta == null || !RUTA_PERMITIDA.matcher(ruta).matches() || ruta.contains("..")) {
            throw new ModuloException(0, "ruta_invalida", "ruta de descarga no permitida: " + ruta, null);
        }
        HttpResponse<InputStream> respuesta = enviar(ruta);
        MessageDigest sha1 = Hashes.digest("SHA-1");
        MessageDigest sha256 = Hashes.digest("SHA-256");
        byte[] inicio = new byte[8];
        long tamano = 0;
        try (InputStream entrada = respuesta.body(); OutputStream salida = Files.newOutputStream(destino)) {
            byte[] bufer = new byte[64 * 1024];
            for (int leidos; (leidos = entrada.read(bufer)) > 0; ) {
                if (tamano < inicio.length) {
                    System.arraycopy(bufer, 0, inicio, (int) tamano, (int) Math.min(leidos, inicio.length - tamano));
                }
                sha1.update(bufer, 0, leidos);
                sha256.update(bufer, 0, leidos);
                salida.write(bufer, 0, leidos);
                tamano += leidos;
            }
        }
        return new Descarga(Hashes.hex(sha1), Hashes.hex(sha256), tamano,
                respuesta.headers().firstValue("X-Odoo-Checksum-Sha1").orElse(null),
                Arrays.copyOf(inicio, (int) Math.min(tamano, inicio.length)));
    }

    /**
     * @param sha1Cabecera lo que dijo Odoo en {@code X-Odoo-Checksum-Sha1}
     * @param inicio los primeros bytes, para reconocer un PDF
     */
    public record Descarga(String sha1, String sha256, long tamano, String sha1Cabecera, byte[] inicio) {

        public boolean esPdf() {
            return new String(inicio, StandardCharsets.ISO_8859_1).startsWith("%PDF-");
        }
    }

    private <T> T leer(String ruta, Class<T> tipo) throws IOException, InterruptedException {
        HttpResponse<InputStream> respuesta = enviar(ruta);
        try (InputStream cuerpo = respuesta.body()) {
            return json.readValue(cuerpo, tipo);
        } catch (JacksonException e) {
            throw new IOException("Respuesta de " + ruta + " ilegible: " + e.getOriginalMessage(), e);
        }
    }

    private HttpResponse<InputStream> enviar(String ruta) throws IOException, InterruptedException {
        HttpRequest peticion = HttpRequest.newBuilder(URI.create(base + ruta))
                .timeout(tiempoDeEspera)
                .header("Authorization", "Bearer " + llave)
                .header("Accept", "application/json, application/pdf, */*")
                .GET().build();
        HttpResponse<InputStream> respuesta = http.send(peticion, HttpResponse.BodyHandlers.ofInputStream());
        if (respuesta.statusCode() != 200) {
            throw error(respuesta);
        }
        return respuesta;
    }

    private ModuloException error(HttpResponse<InputStream> respuesta) throws IOException {
        String codigo = null;
        String mensaje;
        try (InputStream cuerpo = respuesta.body()) {
            byte[] bytes = cuerpo.readNBytes(4096);
            mensaje = new String(bytes, StandardCharsets.UTF_8);
            try {
                JsonNode nodo = json.readTree(bytes);
                codigo = nodo.path("error").asString(null);
                mensaje = nodo.path("mensaje").asString(mensaje);
            } catch (JacksonException e) {
                // no es JSON: un proxy, una redirección, o una ruta que no es del módulo
            }
        }
        if (respuesta.statusCode() / 100 == 3) {
            mensaje = "redirige a " + respuesta.headers().firstValue("Location").orElse("?")
                    + " (¿la URL no lleva a la base correcta? revise dbfilter)";
        }
        Duration esperar = respuesta.headers().firstValue("Retry-After").map(ClienteModulo::segundos)
                .orElse(ESPERA_POR_DEFECTO);
        return new ModuloException(respuesta.statusCode(), codigo, mensaje, esperar);
    }

    private static Duration segundos(String valor) {
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(valor.strip())));
        } catch (NumberFormatException e) {
            return ESPERA_POR_DEFECTO;
        }
    }
}
