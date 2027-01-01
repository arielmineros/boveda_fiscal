package bovedafiscal.api.sincronizacion;

import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import bovedafiscal.api.indice.Indice;

/**
 * Cada pocos minutos revisa qué cliente está dentro de su ventana nocturna y no tiene una corrida en curso. Si su
 * carga inicial no ha terminado, la sigue desde el checkpoint; si terminó, lanza un incremental por noche.
 */
@Component
@ConditionalOnProperty(name = "boveda.programacion.activa", havingValue = "true", matchIfMissing = true)
public class ProgramadorNocturno {

    private static final Logger log = LoggerFactory.getLogger(ProgramadorNocturno.class);
    /** Después de una corrida programada fallida se espera esto antes de intentar de nuevo. */
    private static final Duration PAUSA_TRAS_FALLO = Duration.ofMinutes(30);

    private final Indice indice;
    private final SincronizacionService servicio;

    public ProgramadorNocturno(Indice indice, SincronizacionService servicio) {
        this.indice = indice;
        this.servicio = servicio;
    }

    @Scheduled(initialDelayString = "PT30S", fixedDelayString = "${boveda.programacion.cada:PT5M}")
    public void revisar() {
        Instant ahora = Instant.now();
        for (Indice.ClienteRegistrado cliente : indice.clientes()) {
            try {
                revisar(cliente, ahora);
            } catch (ErrorDeSolicitud e) {
                log.warn("Programación de {}: {}", cliente.codigo(), e.getMessage());
            }
        }
    }

    private void revisar(Indice.ClienteRegistrado cliente, Instant ahora) {
        Ventana ventana = Ventana.de(cliente.ventanaInicio(), cliente.ventanaFin(), cliente.zonaHoraria());
        if (!cliente.activo() || !cliente.programada() || !ventana.contiene(ahora) || servicio.enCurso(cliente.id())) {
            return;
        }
        if (indice.huboCorrida(cliente.id(), null, "FALLIDA", "programada", ahora.minus(PAUSA_TRAS_FALLO))) {
            return;
        }
        boolean inicialTerminada = indice.checkpoint(cliente.id()).map(Indice.Checkpoint::inicialTerminada)
                .orElse(false);
        String modo = inicialTerminada ? Parametros.INCREMENTAL : Parametros.INICIAL;
        if (inicialTerminada && indice.huboCorrida(cliente.id(), Parametros.INCREMENTAL, "TERMINADA", "programada",
                ventana.ultimoInicio(ahora))) {
            return;
        }
        servicio.lanzar(cliente.codigo(), SincronizacionService.Solicitud.de(modo), "programada", true);
    }
}
