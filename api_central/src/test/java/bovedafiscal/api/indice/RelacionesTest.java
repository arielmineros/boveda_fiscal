package bovedafiscal.api.indice;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import bovedafiscal.api.indice.Relaciones.Relacion;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class RelacionesTest {

    private final JsonMapper json = JsonMapper.builder().build();

    private JsonNode leer(String texto) {
        return json.readTree(texto.replace('\'', '"'));
    }

    @Test
    void unaNotaDeCreditoCitaSusDocumentos() {
        var extraidas = Relaciones.deDte(leer("""
                {'identificacion': {'tipoDte': '05'},
                 'documentoRelacionado': [
                   {'tipoDocumento': '03', 'tipoGeneracion': 2, 'numeroDocumento': ' 2ad1aeab-b658 ', 'fechaEmision': '2025-09-09'},
                   {'tipoDocumento': '03', 'tipoGeneracion': 1, 'numeroDocumento': 'ccf-00123', 'fechaEmision': 'ayer'},
                   {'tipoDocumento': '03', 'tipoGeneracion': 2, 'numeroDocumento': '2AD1AEAB-B658', 'fechaEmision': '2025-09-09'},
                   {'tipoDocumento': '03', 'tipoGeneracion': 2, 'numeroDocumento': null}]}
                """));
        assertThat(extraidas.codigoEvento()).isNull();
        assertThat(extraidas.relaciones()).containsExactly(
                new Relacion("documento_relacionado", "03", 2, "2AD1AEAB-B658", LocalDate.parse("2025-09-09")),
                // el número de un documento físico se deja como viene
                new Relacion("documento_relacionado", "03", 1, "ccf-00123", null));
    }

    @Test
    void unComprobanteDeRetencionCitaCadaDocumentoRetenido() {
        var extraidas = Relaciones.deDte(leer("""
                {'identificacion': {'tipoDte': '07'}, 'documentoRelacionado': null,
                 'cuerpoDocumento': [
                   {'numItem': 1, 'tipoDte': '03', 'tipoDoc': 2, 'numDocumento': 'aaaa-1', 'fechaEmision': '2025-10-01'},
                   {'numItem': 2, 'tipoDte': '01', 'tipoDoc': 1, 'numDocumento': '555', 'fechaEmision': '2025-10-02'}]}
                """));
        assertThat(extraidas.relaciones()).containsExactly(
                new Relacion("retencion", "03", 2, "AAAA-1", LocalDate.parse("2025-10-01")),
                new Relacion("retencion", "01", 1, "555", LocalDate.parse("2025-10-02")));
    }

    @Test
    void unaFacturaSinRelacionesNoTraeNada() {
        // en una factura, cuerpoDocumento son productos: no se leen como retenciones
        var extraidas = Relaciones.deDte(leer("""
                {'identificacion': {'tipoDte': '03'}, 'cuerpoDocumento': [{'numItem': 1, 'tipoDoc': 2, 'numDocumento': 'X'}]}
                """));
        assertThat(extraidas.relaciones()).isEmpty();
    }

    @Test
    void elEventoDeInvalidacionTraeSuCodigoYElReemplazo() {
        var conReemplazo = Relaciones.deInvalidacion(leer("""
                {'identificacion': {'codigoGeneracion': '66400b3b-a039'},
                 'documento': {'codigoGeneracion': 'ORIGINAL', 'codigoGeneracionR': 'nueva-1'},
                 'motivo': {'tipoAnulacion': 1}}
                """));
        assertThat(conReemplazo.codigoEvento()).isEqualTo("66400B3B-A039");
        assertThat(conReemplazo.relaciones()).containsExactly(new Relacion("reemplazo", null, 2, "NUEVA-1", null));

        var sinReemplazo = Relaciones.deInvalidacion(leer("""
                {'identificacion': {'codigoGeneracion': 'EV'}, 'documento': {'codigoGeneracionR': null}}
                """));
        assertThat(sinReemplazo.relaciones()).isEmpty();
        assertThat(sinReemplazo.codigoEvento()).isEqualTo("EV");
    }
}
