package bovedafiscal.api.sincronizacion;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Lo que necesita una corrida para empezar o reanudarse. Se guarda en {@code corrida.parametros}: así, al reanudar
 * un incremental, se usan los mismos filtros con que empezó.
 *
 * @param modo inicial, incremental, rango, documento, verificar, relaciones o copiar
 * @param desde rango: primera fecha de emisión
 * @param hasta rango: última fecha de emisión, incluida
 * @param codigoGeneracion documento: el que se quiere
 * @param maxArchivos descargas como máximo en cada ejecución; 0 = sin límite
 * @param enSeco solo lista y cuenta: no descarga ni escribe en el índice
 * @param respetarVentana se detiene al cerrarse la ventana nocturna (las programadas)
 * @param modificadoDesde incremental: filtro {@code modificado_desde} del módulo
 * @param adjuntoDespuesDeId incremental: filtro {@code adjunto_despues_de_id} del módulo
 * @param marcaNueva incremental: la marca de agua que queda si la corrida termina bien
 * @param adjuntoNuevo incremental: el último adjunto visto que queda si la corrida termina bien
 */
public record Parametros(
        String modo,
        LocalDate desde,
        LocalDate hasta,
        String codigoGeneracion,
        int maxArchivos,
        boolean enSeco,
        boolean respetarVentana,
        Instant modificadoDesde,
        Long adjuntoDespuesDeId,
        Instant marcaNueva,
        Long adjuntoNuevo) {

    public static final String INICIAL = "inicial";
    public static final String INCREMENTAL = "incremental";
    public static final String RANGO = "rango";
    public static final String DOCUMENTO = "documento";
    public static final String VERIFICAR = "verificar";
    public static final String RELACIONES = "relaciones";
    public static final String COPIAR = "copiar";

    Parametros conFiltros(Instant modificadoDesde, long adjuntoDespuesDeId, Instant marcaNueva, long adjuntoNuevo) {
        return new Parametros(modo, desde, hasta, codigoGeneracion, maxArchivos, enSeco, respetarVentana,
                modificadoDesde, adjuntoDespuesDeId, marcaNueva, adjuntoNuevo);
    }
}
