package bovedafiscal.api.modulo;

import java.math.BigDecimal;
import java.util.List;

import tools.jackson.databind.JsonNode;

/**
 * Las respuestas del módulo {@code boveda_fiscal} (contrato v1). Los nombres en JSON van en snake_case
 * ({@code spring.jackson.property-naming-strategy}). Los campos que el módulo agregue después se ignoran.
 */
public final class Contrato {

    public static final String VERSION = "v1";
    public static final String PREFIJO = "/boveda/v1/";

    private Contrato() {
    }

    /** {@code GET /boveda/v1/info}. {@code hora} y los dos últimos ids marcan desde dónde parte el incremental. */
    public record Info(
            String contrato,
            String modulo,
            String odoo,
            String base,
            String hora,
            long ultimoMoveId,
            long ultimoAttachmentId,
            JsonNode conteos) {
    }

    /** {@code GET /boveda/v1/documentos}. {@code siguienteDespuesDeId} es null en la última página. */
    public record Pagina(List<Documento> documentos, Long siguienteDespuesDeId) {
        public Pagina {
            documentos = documentos == null ? List.of() : documentos;
        }
    }

    public record Documento(
            long moveId,
            String moveName,
            String codigoGeneracion,
            String numeroControl,
            String tipoDte,
            String estadoDte,
            String fechaEmision,
            Receptor receptor,
            BigDecimal montoTotal,
            String moneda,
            String writeDate,
            List<Adjunto> adjuntos,
            List<Anomalia> anomalias) {

        public Documento {
            adjuntos = adjuntos == null ? List.of() : adjuntos;
            anomalias = anomalias == null ? List.of() : anomalias;
        }
    }

    public record Receptor(String documento, String nombre) {
    }

    /** Un archivo listo para descargar de {@code ruta}. El JSON de invalidación no tiene {@code attachmentId}. */
    public record Adjunto(
            String rol,
            Long attachmentId,
            String ruta,
            String nombre,
            String campo,
            String sha1,
            Long tamano,
            String creado,
            int descartados) {
    }

    public record Anomalia(String tipo, String rol, Long attachmentId, String detalle) {
    }
}
