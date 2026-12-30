package bovedafiscal.api.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import bovedafiscal.api.config.BovedaProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Las rutas /api/admin exigen el token de administración. Sin token configurado, quedan cerradas. */
@Component
public class FiltroAdmin extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(FiltroAdmin.class);

    private final byte[] esperado;

    public FiltroAdmin(BovedaProperties props) {
        String token = props.admin().token();
        this.esperado = token == null || token.isBlank() ? null : ("Bearer " + token.strip()).getBytes(StandardCharsets.UTF_8);
        if (esperado == null) {
            log.warn("No hay boveda.admin.token (BOVEDA_ADMIN_TOKEN): las rutas /api/admin quedan cerradas");
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest peticion) {
        return !peticion.getRequestURI().startsWith("/api/admin");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest peticion, HttpServletResponse respuesta, FilterChain cadena)
            throws ServletException, IOException {
        String cabecera = peticion.getHeader("Authorization");
        if (esperado != null && cabecera != null
                && MessageDigest.isEqual(esperado, cabecera.strip().getBytes(StandardCharsets.UTF_8))) {
            cadena.doFilter(peticion, respuesta);
            return;
        }
        respuesta.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        respuesta.setHeader("WWW-Authenticate", "Bearer");
        respuesta.setContentType(MediaType.APPLICATION_JSON_VALUE);
        respuesta.setCharacterEncoding("UTF-8");
        respuesta.getWriter().write(esperado == null
                ? "{\"error\":\"no_autorizado\",\"mensaje\":\"Falta configurar BOVEDA_ADMIN_TOKEN\"}"
                : "{\"error\":\"no_autorizado\",\"mensaje\":\"Token de administración ausente o incorrecto\"}");
    }
}
