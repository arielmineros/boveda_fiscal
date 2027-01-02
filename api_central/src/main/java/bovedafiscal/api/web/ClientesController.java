package bovedafiscal.api.web;

import java.net.URI;
import java.time.LocalTime;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import bovedafiscal.api.config.CifradoLlaves;
import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;

/** Alta y cambio de empresas desde la web. La llave se puede escribir, pero ninguna ruta la devuelve. */
@RestController
@RequestMapping("/api/admin/clientes")
public class ClientesController {

    private static final Pattern CODIGO = Pattern.compile("[a-z0-9][a-z0-9_-]{0,39}");
    private static final Pattern HORA = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");
    private static final Pattern USUARIO = Pattern.compile("[a-z0-9._@-]{3,80}");
    private static final Set<String> LOCALES = Set.of("localhost", "127.0.0.1");

    /** {@code codigo} solo se usa al crear; {@code llave} vacía al editar = se conserva la que hay. */
    public record Datos(String codigo, String nombre, String url, String llave, String ventanaInicio,
                        String ventanaFin, Boolean programada) {
    }

    private final Indice indice;
    private final CifradoLlaves cifrado;
    private final Sesiones sesiones;

    public ClientesController(Indice indice, CifradoLlaves cifrado, Sesiones sesiones) {
        this.sesiones = sesiones;
        this.indice = indice;
        this.cifrado = cifrado;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public void crear(@RequestBody Datos d) {
        String codigo = texto(d.codigo());
        if (!CODIGO.matcher(codigo).matches()) {
            throw ErrorDeSolicitud.invalida("El código va en minúsculas, números, - o _ (hasta 40)");
        }
        String llave = texto(d.llave());
        if (llave.isEmpty()) {
            throw ErrorDeSolicitud.invalida("Falta la llave de la empresa");
        }
        Indice.DatosCliente datos = validar(d);
        if (!indice.crearDesdeWeb(codigo, datos, cifrado.cifrar(codigo, llave))) {
            throw ErrorDeSolicitud.conflicto("Ya hay una empresa con el código " + codigo);
        }
    }

    @PutMapping("/{codigo}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void editar(@PathVariable String codigo, @RequestBody Datos d) {
        Indice.ClienteRegistrado actual = indice.cliente(codigo)
                .orElseThrow(() -> ErrorDeSolicitud.noEncontrado("No hay una empresa con el código " + codigo));
        Indice.DatosCliente datos = validar(d);
        String llave = texto(d.llave());
        // si no, la llave guardada se enviaría a la dirección nueva
        if (llave.isEmpty() && !datos.url().equals(actual.urlBase())) {
            throw ErrorDeSolicitud.invalida("Al cambiar la dirección hay que volver a escribir la llave");
        }
        indice.editarDesdeWeb(actual.id(), datos, llave.isEmpty() ? null : cifrado.cifrar(codigo, llave));
    }

    public record Usuario(String usuario, String clave) {
    }

    /** Crea o reemplaza el usuario con el que la empresa consulta sus documentos. */
    @PutMapping("/{codigo}/usuario")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void guardarUsuario(@PathVariable String codigo, @RequestBody Usuario u) {
        long id = buscar(codigo).id();
        String usuario = texto(u.usuario()).toLowerCase();
        if (!USUARIO.matcher(usuario).matches()) {
            throw ErrorDeSolicitud.invalida("El usuario va de 3 a 80 letras, números, punto, @, - o _");
        }
        String clave = u.clave() == null ? "" : u.clave();
        if (clave.length() < Sesiones.CLAVE_MINIMA || clave.length() > 200) {
            throw ErrorDeSolicitud.invalida("La contraseña necesita al menos " + Sesiones.CLAVE_MINIMA + " caracteres");
        }
        if (usuario.equals(sesiones.adminUsuario()) || !indice.guardarUsuario(id, usuario, sesiones.hash(clave))) {
            throw ErrorDeSolicitud.conflicto("Ese nombre de usuario ya está en uso");
        }
        sesiones.cerrarLasDe(id);
    }

    @DeleteMapping("/{codigo}/usuario")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void quitarUsuario(@PathVariable String codigo) {
        long id = buscar(codigo).id();
        indice.quitarUsuario(id);
        sesiones.cerrarLasDe(id);
    }

    private Indice.ClienteRegistrado buscar(String codigo) {
        return indice.cliente(codigo)
                .orElseThrow(() -> ErrorDeSolicitud.noEncontrado("No hay una empresa con el código " + codigo));
    }

    private static Indice.DatosCliente validar(Datos d) {
        String nombre = texto(d.nombre());
        if (nombre.isEmpty()) {
            throw ErrorDeSolicitud.invalida("Falta el nombre");
        }
        String url = texto(d.url()).replaceAll("/+$", "");
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw ErrorDeSolicitud.invalida("La dirección de Odoo no es válida");
        }
        if (uri.getHost() == null || !"https".equals(uri.getScheme())
                && !("http".equals(uri.getScheme()) && LOCALES.contains(uri.getHost()))) {
            throw ErrorDeSolicitud.invalida("La dirección de Odoo debe empezar con https://");
        }
        String inicio = texto(d.ventanaInicio());
        String fin = texto(d.ventanaFin());
        if (!HORA.matcher(inicio).matches() || !HORA.matcher(fin).matches()) {
            throw ErrorDeSolicitud.invalida("Las horas van como HH:MM");
        }
        return new Indice.DatosCliente(nombre, url, LocalTime.parse(inicio), LocalTime.parse(fin),
                Boolean.TRUE.equals(d.programada()));
    }

    private static String texto(String s) {
        return s == null ? "" : s.strip();
    }
}
