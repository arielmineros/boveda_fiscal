package bovedafiscal.api.almacen;

import java.time.LocalDate;
import java.util.regex.Pattern;

/**
 * La ruta de un archivo en el almacén: {@code cliente/año/mes/tipo_dte/codigo-generacion.{json,pdf}}, y
 * {@code codigo-generacion.invalidacion.{json,pdf}} para los de invalidación. Es la misma en disco y en S3.
 */
public final class RutaLogica {

    private static final Pattern CLIENTE = Pattern.compile("[a-z0-9][a-z0-9_-]{0,39}");
    private static final Pattern NO_PERMITIDO = Pattern.compile("[^A-Za-z0-9_-]");

    private RutaLogica() {
    }

    /** Sin fecha de emisión, el archivo va a {@code 0000/00}; sin tipo, a {@code sin-tipo}. */
    public static String de(String cliente, LocalDate fechaEmision, String tipoDte, String codigoGeneracion, Rol rol) {
        if (cliente == null || !CLIENTE.matcher(cliente).matches()) {
            throw new IllegalArgumentException("código de cliente inválido: " + cliente);
        }
        String codigo = limpiar(codigoGeneracion);
        if (codigo.isEmpty()) {
            throw new IllegalArgumentException("falta el código de generación");
        }
        String tipo = limpiar(tipoDte);
        return String.join("/",
                cliente,
                fechaEmision == null ? "0000" : "%04d".formatted(fechaEmision.getYear()),
                fechaEmision == null ? "00" : "%02d".formatted(fechaEmision.getMonthValue()),
                tipo.isEmpty() ? "sin-tipo" : tipo,
                codigo + rol.sufijo());
    }

    /** La de una versión anterior: {@code carpeta/_versiones/codigo.<sha256 corto>.ext}. */
    static String deVersion(String ruta, String sha256) {
        int barra = ruta.lastIndexOf('/');
        String carpeta = ruta.substring(0, barra + 1);
        String nombre = ruta.substring(barra + 1);
        int punto = nombre.lastIndexOf('.');
        return carpeta + "_versiones/" + nombre.substring(0, punto) + "." + sha256.substring(0, 16)
                + nombre.substring(punto);
    }

    /** Solo letras, números, - y _: nada que pueda salirse de la carpeta. */
    static String limpiar(String parte) {
        return parte == null ? "" : NO_PERMITIDO.matcher(parte.strip()).replaceAll("_");
    }
}
