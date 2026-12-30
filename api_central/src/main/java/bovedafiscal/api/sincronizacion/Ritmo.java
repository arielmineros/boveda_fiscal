package bovedafiscal.api.sincronizacion;

import java.time.Duration;

/**
 * Cuántas peticiones por segundo se le hacen a un Odoo. Nunca más que el máximo; baja a la mitad si Odoo responde
 * lento o pide esperar, y vuelve a subir poco a poco cuando responde bien. Una instancia por corrida, en un solo hilo.
 */
public final class Ritmo {

    /** Para probar sin esperar de verdad. */
    public interface Reloj {
        long nanos();

        void dormir(Duration duracion) throws InterruptedException;

        Reloj SISTEMA = new Reloj() {
            @Override
            public long nanos() {
                return System.nanoTime();
            }

            @Override
            public void dormir(Duration duracion) throws InterruptedException {
                Thread.sleep(duracion);
            }
        };
    }

    static final int RAPIDAS_PARA_SUBIR = 20;

    private final double maximo;
    private final double minimo;
    private final Duration lenta;
    private final Reloj reloj;
    private double actual;
    private long siguiente;
    private int rapidasSeguidas;

    public Ritmo(double maximo, Duration lenta) {
        this(maximo, lenta, Reloj.SISTEMA);
    }

    Ritmo(double maximo, Duration lenta, Reloj reloj) {
        if (!(maximo > 0)) {
            throw new IllegalArgumentException("el ritmo debe ser mayor que 0");
        }
        this.maximo = maximo;
        this.minimo = Math.min(0.2, maximo);
        this.lenta = lenta;
        this.reloj = reloj;
        this.actual = maximo;
        this.siguiente = reloj.nanos();
    }

    /** Espera hasta que toque la siguiente petición. */
    public void esperarTurno() throws InterruptedException {
        long ahora = reloj.nanos();
        if (siguiente > ahora) {
            reloj.dormir(Duration.ofNanos(siguiente - ahora));
        }
        siguiente = Math.max(ahora, siguiente) + (long) (1e9 / actual);
    }

    /** Anota cuánto tardó la respuesta. */
    public void registrar(Duration latencia) {
        if (latencia.compareTo(lenta) > 0) {
            bajar();
        } else if (actual < maximo && ++rapidasSeguidas >= RAPIDAS_PARA_SUBIR) {
            actual = Math.min(maximo, actual * 1.25);
            rapidasSeguidas = 0;
        }
    }

    /** Odoo pidió esperar (429 o 503): se espera lo que pidió y se sigue a la mitad del ritmo. */
    public void esperarYBajar(Duration espera) throws InterruptedException {
        bajar();
        reloj.dormir(espera);
        siguiente = reloj.nanos();
    }

    public double actual() {
        return actual;
    }

    private void bajar() {
        actual = Math.max(minimo, actual / 2);
        rapidasSeguidas = 0;
    }
}
