package bovedafiscal.api.indice;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import tools.jackson.databind.JsonNode;

/** Lee del JSON de un DTE o de su evento de invalidación con qué otros documentos se relaciona. */
public final class Relaciones {

    public static final String DOCUMENTO_RELACIONADO = "documento_relacionado";
    public static final String RETENCION = "retencion";
    public static final String REEMPLAZO = "reemplazo";

    /**
     * @param tipoGeneracion 1 = físico, 2 = electrónico; null si el JSON no lo dice
     * @param numeroDocumento código de generación (en mayúsculas) si es electrónico, o el número del documento físico
     */
    public record Relacion(String tipo, String tipoDte, Integer tipoGeneracion, String numeroDocumento,
                           LocalDate fechaEmision) {
    }

    /** @param codigoEvento código de generación del evento de invalidación; null en un DTE */
    public record Extraidas(List<Relacion> relaciones, String codigoEvento) {
    }

    private Relaciones() {
    }

    /** De un DTE: {@code documentoRelacionado} y, en un comprobante de retención (07), cada línea del cuerpo. */
    public static Extraidas deDte(JsonNode dte) {
        Map<String, Relacion> unicas = new LinkedHashMap<>();
        for (JsonNode r : dte.path("documentoRelacionado")) {
            agregar(unicas, DOCUMENTO_RELACIONADO, r.path("tipoDocumento"), r.path("tipoGeneracion"),
                    r.path("numeroDocumento"), r.path("fechaEmision"));
        }
        if ("07".equals(texto(dte.path("identificacion").path("tipoDte")))) {
            for (JsonNode linea : dte.path("cuerpoDocumento")) {
                agregar(unicas, RETENCION, linea.path("tipoDte"), linea.path("tipoDoc"), linea.path("numDocumento"),
                        linea.path("fechaEmision"));
            }
        }
        return new Extraidas(List.copyOf(unicas.values()), null);
    }

    /** Del evento de invalidación: su propio código y, si se invalidó para reemplazarla, la factura nueva. */
    public static Extraidas deInvalidacion(JsonNode evento) {
        Map<String, Relacion> unicas = new LinkedHashMap<>();
        JsonNode documento = evento.path("documento");
        agregar(unicas, REEMPLAZO, null, null, documento.path("codigoGeneracionR"), null);
        String codigo = texto(evento.path("identificacion").path("codigoGeneracion"));
        return new Extraidas(List.copyOf(unicas.values()), codigo == null ? null : codigo.toUpperCase());
    }

    private static void agregar(Map<String, Relacion> unicas, String tipo, JsonNode tipoDte, JsonNode generacion,
                                JsonNode numero, JsonNode fecha) {
        String numeroDocumento = texto(numero);
        if (numeroDocumento == null) {
            return;
        }
        Integer tipoGeneracion = generacion == null ? null : entero(generacion);
        // reemplazo: codigoGeneracionR siempre es un código de generación
        if (REEMPLAZO.equals(tipo)) {
            tipoGeneracion = 2;
        }
        if (Objects.equals(tipoGeneracion, 2)) {
            numeroDocumento = numeroDocumento.toUpperCase();
        }
        unicas.putIfAbsent(numeroDocumento, new Relacion(tipo, tipoDte == null ? null : texto(tipoDte),
                tipoGeneracion, numeroDocumento, fecha == null ? null : fecha(texto(fecha))));
    }

    private static String texto(JsonNode nodo) {
        if (nodo == null || nodo.isMissingNode() || nodo.isNull()) {
            return null;
        }
        String valor = nodo.isValueNode() ? nodo.asString().strip() : null;
        return valor == null || valor.isEmpty() ? null : valor;
    }

    private static Integer entero(JsonNode nodo) {
        String valor = texto(nodo);
        try {
            return valor == null ? null : Integer.valueOf(valor);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate fecha(String valor) {
        try {
            return valor == null ? null : LocalDate.parse(valor);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
