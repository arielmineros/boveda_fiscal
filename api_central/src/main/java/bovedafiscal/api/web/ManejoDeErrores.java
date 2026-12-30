package bovedafiscal.api.web;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;

/** Errores como JSON con {@code error} y {@code mensaje}, igual que el módulo de Odoo. */
@RestControllerAdvice
public class ManejoDeErrores {

    @ExceptionHandler(ErrorDeSolicitud.class)
    ResponseEntity<Map<String, String>> solicitud(ErrorDeSolicitud e) {
        return ResponseEntity.status(e.estado()).body(Map.of("error", e.codigo(), "mensaje", e.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> ilegible(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("error", "solicitud_invalida",
                "mensaje", "Cuerpo o parámetro inválido (fechas en AAAA-MM-DD, números enteros)"));
    }
}
