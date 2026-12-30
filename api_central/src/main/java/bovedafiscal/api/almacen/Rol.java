package bovedafiscal.api.almacen;

import java.util.Arrays;

/** Para qué sirve cada archivo de un documento, con el nombre que usa el contrato del módulo. */
public enum Rol {
    DTE_JSON("dte_json", ".json"),
    DTE_PDF("dte_pdf", ".pdf"),
    INVALIDACION_JSON("invalidacion_json", ".invalidacion.json"),
    INVALIDACION_PDF("invalidacion_pdf", ".invalidacion.pdf");

    private final String codigo;
    private final String sufijo;

    Rol(String codigo, String sufijo) {
        this.codigo = codigo;
        this.sufijo = sufijo;
    }

    public String codigo() {
        return codigo;
    }

    /** Lo que va después del código de generación en el nombre del archivo. */
    public String sufijo() {
        return sufijo;
    }

    public boolean esPdf() {
        return sufijo.endsWith(".pdf");
    }

    public static Rol de(String codigo) {
        return Arrays.stream(values()).filter(r -> r.codigo.equals(codigo)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("rol desconocido: " + codigo));
    }
}
