package bovedafiscal.api.sincronizacion;

/** Un pedido que no se puede atender; {@code estado} es el código HTTP con que se responde. */
public class ErrorDeSolicitud extends RuntimeException {

    private final int estado;
    private final String codigo;

    private ErrorDeSolicitud(int estado, String codigo, String mensaje) {
        super(mensaje);
        this.estado = estado;
        this.codigo = codigo;
    }

    public static ErrorDeSolicitud invalida(String mensaje) {
        return new ErrorDeSolicitud(400, "solicitud_invalida", mensaje);
    }

    public static ErrorDeSolicitud noAutorizado(String mensaje) {
        return new ErrorDeSolicitud(401, "no_autorizado", mensaje);
    }

    public static ErrorDeSolicitud prohibido(String mensaje) {
        return new ErrorDeSolicitud(403, "prohibido", mensaje);
    }

    public static ErrorDeSolicitud demasiadosIntentos(String mensaje) {
        return new ErrorDeSolicitud(429, "demasiados_intentos", mensaje);
    }

    public static ErrorDeSolicitud noEncontrado(String mensaje) {
        return new ErrorDeSolicitud(404, "no_encontrado", mensaje);
    }

    public static ErrorDeSolicitud conflicto(String mensaje) {
        return new ErrorDeSolicitud(409, "conflicto", mensaje);
    }

    public int estado() {
        return estado;
    }

    public String codigo() {
        return codigo;
    }
}
