package bovedafiscal.api.modulo;

import java.time.Duration;

/** El módulo respondió con un error. {@code codigo} es el campo {@code error} de su respuesta, si lo trae. */
public class ModuloException extends RuntimeException {

    private final int estado;
    private final String codigo;
    private final Duration esperar;

    public ModuloException(int estado, String codigo, String mensaje, Duration esperar) {
        super("HTTP %d %s: %s".formatted(estado, codigo, mensaje));
        this.estado = estado;
        this.codigo = codigo;
        this.esperar = esperar;
    }

    public int estado() {
        return estado;
    }

    public String codigo() {
        return codigo;
    }

    /** 429 o 503: Odoo está cargado y pide esperar. */
    public boolean ocupado() {
        return estado == 429 || estado == 503 && !"configuracion_invalida".equals(codigo);
    }

    /** Lo que pidió esperar en {@code Retry-After}. */
    public Duration esperar() {
        return esperar;
    }
}
