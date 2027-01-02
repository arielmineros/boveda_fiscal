package bovedafiscal.api.web;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import bovedafiscal.api.config.BovedaProperties;
import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;

/**
 * Quién puede entrar. El administrador se define en el entorno y cada empresa tiene un usuario guardado en la base.
 * Las sesiones viven en memoria: al reiniciar la API hay que volver a entrar.
 */
@Component
public class Sesiones {

    /** @param clienteId la empresa del usuario; null en un administrador */
    public record Sesion(Long clienteId, Instant vence) {
        public boolean esAdmin() {
            return clienteId == null;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(Sesiones.class);
    private static final Duration DURACION = Duration.ofHours(8);
    private static final int FALLOS_MAXIMOS = 10;
    private static final Duration BLOQUEO = Duration.ofMinutes(5);
    private static final int VUELTAS = 210_000;
    static final int CLAVE_MINIMA = 10;

    private record Fallos(int cuantos, Instant ultimo) {
    }

    private final Map<String, Sesion> sesiones = new ConcurrentHashMap<>();
    private final Map<String, Fallos> fallos = new ConcurrentHashMap<>();
    private final SecureRandom azar = new SecureRandom();
    private final Indice indice;
    private final String token;
    private final String adminUsuario;
    private final String adminClave;
    /** Para que un usuario que no existe tarde lo mismo que uno con la clave equivocada. */
    private final String hashDeRelleno;

    public Sesiones(BovedaProperties props, Indice indice) {
        this.indice = indice;
        this.token = props.admin().token().strip();
        this.adminUsuario = props.admin().usuario().strip().toLowerCase();
        String clave = props.admin().clave();
        if (!clave.isEmpty() && clave.length() < CLAVE_MINIMA) {
            log.warn("BOVEDA_ADMIN_CLAVE tiene menos de {} caracteres: el login de administrador queda cerrado",
                    CLAVE_MINIMA);
            clave = "";
        } else if (clave.isEmpty()) {
            log.warn("No hay BOVEDA_ADMIN_CLAVE: nadie puede entrar a la web como administrador");
        }
        this.adminClave = clave;
        this.hashDeRelleno = hash("relleno-que-nadie-usa");
    }

    public String adminUsuario() {
        return adminUsuario;
    }

    /** @return el identificador de la sesión nueva */
    public String entrar(String usuario, String clave) {
        String nombre = usuario.strip().toLowerCase();
        Instant ahora = Instant.now();
        Fallos previos = fallos.get(nombre);
        if (previos != null && previos.ultimo().plus(BLOQUEO).isBefore(ahora)) {
            fallos.remove(nombre);
        } else if (previos != null && previos.cuantos() >= FALLOS_MAXIMOS) {
            throw ErrorDeSolicitud.demasiadosIntentos("Demasiados intentos. Espere unos minutos");
        }
        Long clienteId = null;
        boolean correcta;
        if (nombre.equals(adminUsuario)) {
            correcta = !adminClave.isEmpty() && iguales(adminClave, clave);
        } else {
            var registrado = indice.usuarioEmpresa(nombre);
            correcta = coincide(clave, registrado.map(Indice.UsuarioEmpresa::claveHash).orElse(hashDeRelleno))
                    && registrado.isPresent();
            clienteId = registrado.map(Indice.UsuarioEmpresa::clienteId).orElse(null);
        }
        if (!correcta) {
            if (fallos.size() > 10_000) {
                fallos.clear();
            }
            fallos.merge(nombre, new Fallos(1, ahora), (a, b) -> new Fallos(a.cuantos() + 1, ahora));
            throw ErrorDeSolicitud.noAutorizado("Usuario o contraseña incorrectos");
        }
        fallos.remove(nombre);
        sesiones.values().removeIf(s -> s.vence().isBefore(ahora));
        byte[] bytes = new byte[32];
        azar.nextBytes(bytes);
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sesiones.put(id, new Sesion(clienteId, ahora.plus(DURACION)));
        return id;
    }

    /** La sesión de esa cabecera Authorization, o null. El token de administración sirve para los scripts. */
    public Sesion de(String cabecera) {
        if (cabecera == null || !cabecera.startsWith("Bearer ")) {
            return null;
        }
        String valor = cabecera.substring(7).strip();
        if (!token.isEmpty() && iguales(token, valor)) {
            return new Sesion(null, Instant.MAX);
        }
        Sesion sesion = sesiones.get(valor);
        return sesion == null || sesion.vence().isBefore(Instant.now()) ? null : sesion;
    }

    public void salir(String cabecera) {
        if (cabecera != null && cabecera.startsWith("Bearer ")) {
            sesiones.remove(cabecera.substring(7).strip());
        }
    }

    /** Al cambiar o quitar el acceso de una empresa. */
    public void cerrarLasDe(long clienteId) {
        sesiones.values().removeIf(s -> s.clienteId() != null && s.clienteId() == clienteId);
    }

    public String hash(String clave) {
        byte[] sal = new byte[16];
        azar.nextBytes(sal);
        Base64.Encoder b64 = Base64.getEncoder();
        return b64.encodeToString(sal) + ":" + b64.encodeToString(derivar(clave, sal));
    }

    private static boolean coincide(String clave, String guardado) {
        String[] partes = guardado.split(":");
        return MessageDigest.isEqual(Base64.getDecoder().decode(partes[1]),
                derivar(clave, Base64.getDecoder().decode(partes[0])));
    }

    private static byte[] derivar(String clave, byte[] sal) {
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(new PBEKeySpec(clave.toCharArray(), sal, VUELTAS, 256)).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean iguales(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
