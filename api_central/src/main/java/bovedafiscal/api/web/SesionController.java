package bovedafiscal.api.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;

/** Entrar y salir de la web. */
@RestController
@RequestMapping("/api/sesion")
public class SesionController {

    public record Credenciales(String usuario, String clave) {
    }

    private final Sesiones sesiones;
    private final Indice indice;

    public SesionController(Sesiones sesiones, Indice indice) {
        this.sesiones = sesiones;
        this.indice = indice;
    }

    @Publico
    @PostMapping
    public Map<String, Object> entrar(@RequestBody Credenciales c) {
        if (c.usuario() == null || c.clave() == null || c.clave().length() > 200) {
            throw ErrorDeSolicitud.invalida("Faltan el usuario y la contraseña");
        }
        String id = sesiones.entrar(c.usuario(), c.clave());
        Sesiones.Sesion sesion = sesiones.de("Bearer " + id);
        Map<String, Object> vista = new LinkedHashMap<>();
        vista.put("token", id);
        vista.put("rol", sesion.esAdmin() ? "admin" : "empresa");
        if (!sesion.esAdmin()) {
            vista.put("empresa", indice.nombreCliente(sesion.clienteId()));
        }
        return vista;
    }

    @Publico
    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void salir(@RequestHeader(name = "Authorization", required = false) String cabecera) {
        sesiones.salir(cabecera);
    }
}
