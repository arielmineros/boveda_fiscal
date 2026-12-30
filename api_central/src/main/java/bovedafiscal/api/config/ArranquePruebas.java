package bovedafiscal.api.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;
import bovedafiscal.api.sincronizacion.Parametros;
import bovedafiscal.api.sincronizacion.SincronizacionService;

/**
 * Ambiente de pruebas: al arrancar lanza una corrida por cliente, hasta {@code boveda.sincronizacion.max-archivos}.
 * La primera vez es la carga inicial; cada arranque siguiente sigue donde quedó la anterior, y cuando la carga
 * inicial termina pasa a incremental.
 */
@Component
@ConditionalOnProperty("boveda.pruebas.sincronizar-al-iniciar")
public class ArranquePruebas {

    private static final Logger log = LoggerFactory.getLogger(ArranquePruebas.class);

    private final Indice indice;
    private final SincronizacionService servicio;

    public ArranquePruebas(Indice indice, SincronizacionService servicio) {
        this.indice = indice;
        this.servicio = servicio;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void sincronizar() {
        for (Indice.ClienteRegistrado cliente : indice.clientes()) {
            if (!cliente.activo()) {
                continue;
            }
            boolean inicialTerminada = indice.checkpoint(cliente.id()).map(Indice.Checkpoint::inicialTerminada)
                    .orElse(false);
            String modo = inicialTerminada ? Parametros.INCREMENTAL : Parametros.INICIAL;
            try {
                Indice.Corrida corrida = servicio.lanzar(cliente.codigo(), SincronizacionService.Solicitud.de(modo),
                        "arranque", false);
                log.info("Pruebas: corrida {} lanzada para {} en modo {}. Avance: GET /api/admin/sincronizaciones/{}",
                        corrida.id(), cliente.codigo(), modo, corrida.id());
            } catch (ErrorDeSolicitud e) {
                log.warn("Pruebas: no se lanzó la corrida de {}: {}", cliente.codigo(), e.getMessage());
            }
        }
    }
}
