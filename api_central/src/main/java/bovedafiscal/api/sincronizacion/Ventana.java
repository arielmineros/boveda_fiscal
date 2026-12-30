package bovedafiscal.api.sincronizacion;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** Horario en que se puede sincronizar un cliente, en su hora local. Si el fin es menor que el inicio, cruza la medianoche. */
public record Ventana(LocalTime inicio, LocalTime fin, ZoneId zona) {

    public static Ventana de(String inicio, String fin, String zona) {
        return new Ventana(LocalTime.parse(inicio), LocalTime.parse(fin), ZoneId.of(zona));
    }

    /** Con inicio igual al fin, la ventana está siempre abierta. */
    public boolean contiene(Instant instante) {
        if (inicio.equals(fin)) {
            return true;
        }
        LocalTime hora = instante.atZone(zona).toLocalTime();
        return inicio.isBefore(fin)
                ? !hora.isBefore(inicio) && hora.isBefore(fin)
                : !hora.isBefore(inicio) || hora.isBefore(fin);
    }

    /** Cuándo empezó la ventana abierta en {@code instante}, o la última que se abrió. */
    public Instant ultimoInicio(Instant instante) {
        ZonedDateTime ahora = instante.atZone(zona);
        ZonedDateTime hoy = ahora.with(inicio);
        return (hoy.isAfter(ahora) ? hoy.minusDays(1) : hoy).toInstant();
    }
}
