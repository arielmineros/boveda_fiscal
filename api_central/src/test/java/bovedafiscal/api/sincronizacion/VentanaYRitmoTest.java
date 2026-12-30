package bovedafiscal.api.sincronizacion;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class VentanaYRitmoTest {

    // El Salvador es UTC-6 todo el año
    private static Instant local(String fechaHora) {
        return Instant.parse(fechaHora + ":00Z").plus(Duration.ofHours(6));
    }

    @Test
    void laVentanaNocturnaCruzaLaMedianoche() {
        Ventana ventana = Ventana.de("22:00", "05:00", "America/El_Salvador");

        assertThat(ventana.contiene(local("2026-12-17T21:59"))).isFalse();
        assertThat(ventana.contiene(local("2026-12-17T22:00"))).isTrue();
        assertThat(ventana.contiene(local("2026-12-18T04:59"))).isTrue();
        assertThat(ventana.contiene(local("2026-12-18T05:00"))).isFalse();
        assertThat(ventana.ultimoInicio(local("2026-12-18T03:00"))).isEqualTo(local("2026-12-17T22:00"));
        assertThat(ventana.ultimoInicio(local("2026-12-17T23:00"))).isEqualTo(local("2026-12-17T22:00"));
        assertThat(Ventana.de("00:00", "00:00", "America/El_Salvador").contiene(local("2026-12-17T12:00"))).isTrue();
        assertThat(Ventana.de("01:00", "03:00", "America/El_Salvador").contiene(local("2026-12-17T02:00"))).isTrue();
    }

    /** Un reloj que avanza solo cuando se duerme. */
    static final class RelojFalso implements Ritmo.Reloj {
        long ahora;
        final List<Duration> esperas = new ArrayList<>();

        @Override
        public long nanos() {
            return ahora;
        }

        @Override
        public void dormir(Duration duracion) {
            esperas.add(duracion);
            ahora += duracion.toNanos();
        }
    }

    @Test
    void elRitmoEspaciaLasPeticionesYBajaSiOdooSePoneLento() throws InterruptedException {
        RelojFalso reloj = new RelojFalso();
        Ritmo ritmo = new Ritmo(4, Duration.ofSeconds(2), reloj);

        for (int i = 0; i < 5; i++) {
            ritmo.esperarTurno();
        }
        // la primera no espera; las otras, 1/4 de segundo cada una
        assertThat(reloj.esperas).hasSize(4).allMatch(d -> d.equals(Duration.ofMillis(250)));

        ritmo.registrar(Duration.ofSeconds(3));
        assertThat(ritmo.actual()).isEqualTo(2);
        ritmo.esperarYBajar(Duration.ofSeconds(60));
        assertThat(ritmo.actual()).isEqualTo(1);
        assertThat(reloj.esperas.getLast()).isEqualTo(Duration.ofSeconds(60));

        // vuelve a subir de a poco, sin pasar del máximo
        for (int i = 0; i < Ritmo.RAPIDAS_PARA_SUBIR * 20; i++) {
            ritmo.registrar(Duration.ofMillis(100));
        }
        assertThat(ritmo.actual()).isEqualTo(4);
    }
}
