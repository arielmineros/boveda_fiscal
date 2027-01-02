package bovedafiscal.api.web;

import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Comprueba la sesión según el método que va a atender el pedido, no según el texto de la dirección: así no hay forma
 * de escribirla que se salte la comprobación. Todo exige administrador salvo lo marcado.
 */
@Configuration
public class Acceso implements WebMvcConfigurer, HandlerInterceptor {

    static final String SESION = "boveda.sesion";

    private final Sesiones sesiones;

    public Acceso(Sesiones sesiones) {
        this.sesiones = sesiones;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registro) {
        registro.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest peticion, HttpServletResponse respuesta, Object destino) {
        if (!(destino instanceof HandlerMethod metodo) || metodo.getBean() instanceof ErrorController
                || metodo.hasMethodAnnotation(Publico.class)) {
            return true;
        }
        Sesiones.Sesion sesion = sesiones.de(peticion.getHeader("Authorization"));
        if (sesion == null) {
            throw ErrorDeSolicitud.noAutorizado("La sesión venció o no ha iniciado sesión");
        }
        boolean deEmpresa = metodo.getBeanType().isAnnotationPresent(SoloEmpresa.class);
        if (deEmpresa == sesion.esAdmin()) {
            throw ErrorDeSolicitud.prohibido("Su usuario no tiene acceso a esto");
        }
        peticion.setAttribute(SESION, sesion);
        return true;
    }
}
