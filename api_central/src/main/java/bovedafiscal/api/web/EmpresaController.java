package bovedafiscal.api.web;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Lo único que puede hacer el usuario de una empresa: consultar sus documentos. */
@SoloEmpresa
@RestController
@RequestMapping("/api/empresa")
public class EmpresaController {

    private final Consultas consultas;

    public EmpresaController(Consultas consultas) {
        this.consultas = consultas;
    }

    @GetMapping("/documentos")
    public List<Map<String, Object>> documentos(
            @RequestAttribute(Acceso.SESION) Sesiones.Sesion sesion,
            @RequestParam(name = "codigo_generacion", required = false) String codigoGeneracion,
            @RequestParam(name = "numero_control", required = false) String numeroControl,
            @RequestParam(required = false) LocalDate desde,
            @RequestParam(required = false) LocalDate hasta,
            @RequestParam(defaultValue = "1") int pagina,
            @RequestParam(defaultValue = "20") int limite) {
        return consultas.documentos(sesion.clienteId(), codigoGeneracion, numeroControl, desde, hasta, pagina, limite);
    }

    @GetMapping("/archivos/{id}")
    public ResponseEntity<InputStreamResource> archivo(@RequestAttribute(Acceso.SESION) Sesiones.Sesion sesion,
                                                       @PathVariable long id) throws IOException {
        return consultas.archivo(sesion.clienteId(), id);
    }
}
