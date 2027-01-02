package bovedafiscal.api.web;

import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.core.env.Environment;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import bovedafiscal.api.almacen.AlmacenDocumentos;
import bovedafiscal.api.config.BovedaProperties;
import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;
import bovedafiscal.api.sincronizacion.SincronizacionService;
import tools.jackson.databind.json.JsonMapper;

/** Administración de la sincronización. Solo para administradores; ver {@link Acceso}. */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final Indice indice;
    private final SincronizacionService servicio;
    private final JsonMapper json;
    private final BovedaProperties props;
    private final Environment entorno;
    private final AlmacenDocumentos almacen;
    private final Consultas consultas;

    public AdminController(Indice indice, SincronizacionService servicio, JsonMapper json,
                           BovedaProperties props, Environment entorno, AlmacenDocumentos almacen,
                           Consultas consultas) {
        this.consultas = consultas;
        this.almacen = almacen;
        this.props = props;
        this.entorno = entorno;
        this.indice = indice;
        this.servicio = servicio;
        this.json = json;
    }

    /** Lo que la web necesita saber de la instalación. {@code almacen} dice dónde se están leyendo los archivos. */
    @GetMapping("/estado")
    public Map<String, Object> estado() {
        return Map.of("programacion_activa", props.programacion().activa(),
                "almacen", almacen.deposito() == null ? "disco" : "s3://" + almacen.deposito());
    }

    @GetMapping("/clientes")
    public List<Map<String, Object>> clientes() {
        return indice.clientes().stream().map(c -> {
            Map<String, Object> vista = new LinkedHashMap<>();
            vista.put("codigo", c.codigo());
            vista.put("nombre", c.nombre());
            vista.put("activo", c.activo());
            vista.put("url", c.urlBase());
            vista.put("version_odoo", c.versionOdoo());
            vista.put("version_modulo", c.versionModulo());
            vista.put("ventana", c.ventanaInicio() + "-" + c.ventanaFin() + " " + c.zonaHoraria());
            vista.put("ritmo_maximo", c.ritmoMaximo());
            vista.put("ventana_inicio", c.ventanaInicio());
            vista.put("ventana_fin", c.ventanaFin());
            vista.put("zona_horaria", c.zonaHoraria());
            vista.put("programada", c.programada());
            vista.put("tiene_llave", c.llaveCifrada() != null
                    || c.llaveRef() != null && !entorno.getProperty(c.llaveRef(), "").isBlank());
            vista.put("usuario", indice.usuarioDe(c.id()).orElse(null));
            vista.put("en_curso", servicio.enCurso(c.id()));
            vista.put("checkpoint", indice.checkpoint(c.id()).orElse(null));
            vista.put("indice", indice.resumen(c.id()));
            return vista;
        }).toList();
    }

    /** Lanza una corrida manual. Cuerpo: {@code {"modo": "inicial|incremental|rango|documento|verificar|relaciones|copiar", ...}}. */
    @PostMapping("/clientes/{codigo}/sincronizaciones")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> lanzar(@PathVariable String codigo,
                                      @RequestBody SincronizacionService.Solicitud solicitud) {
        return vista(servicio.lanzar(codigo, solicitud, "manual", false));
    }

    @GetMapping("/clientes/{codigo}/sincronizaciones")
    public List<Map<String, Object>> corridas(@PathVariable String codigo,
                                              @RequestParam(defaultValue = "20") int limite) {
        return indice.corridas(cliente(codigo).id(), Math.clamp(limite, 1, 200)).stream()
                .map(this::vistaCorta).toList();
    }

    /** Busca en el índice; ver {@link Consultas#documentos}. */
    @GetMapping("/clientes/{codigo}/documentos")
    public List<Map<String, Object>> documentos(
            @PathVariable String codigo,
            @RequestParam(name = "codigo_generacion", required = false) String codigoGeneracion,
            @RequestParam(name = "numero_control", required = false) String numeroControl,
            @RequestParam(required = false) LocalDate desde,
            @RequestParam(required = false) LocalDate hasta,
            @RequestParam(defaultValue = "1") int pagina,
            @RequestParam(defaultValue = "20") int limite) {
        return consultas.documentos(cliente(codigo).id(), codigoGeneracion, numeroControl, desde, hasta, pagina,
                limite);
    }

    /** El contenido de un archivo guardado; el {@code id} sale de {@code archivos} en la búsqueda de documentos. */
    @GetMapping("/clientes/{codigo}/archivos/{id}")
    public ResponseEntity<InputStreamResource> archivo(@PathVariable String codigo, @PathVariable long id)
            throws IOException {
        return consultas.archivo(cliente(codigo).id(), id);
    }

    @GetMapping("/sincronizaciones/{id}")
    public Map<String, Object> corrida(@PathVariable long id) {
        Map<String, Object> vista = vista(servicio.corrida(id));
        vista.put("anomalias", indice.anomaliasDeCorrida(id, 200));
        vista.put("diferencias", indice.diferencias(id, 200));
        return vista;
    }

    @PostMapping("/sincronizaciones/{id}/pausar")
    public Map<String, Object> pausar(@PathVariable long id) {
        return vista(servicio.pausar(id));
    }

    @PostMapping("/sincronizaciones/{id}/reanudar")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> reanudar(@PathVariable long id) {
        return vista(servicio.reanudar(id));
    }

    private Map<String, Object> vista(Indice.Corrida c) {
        Map<String, Object> vista = vistaCorta(c);
        vista.put("parametros", json.readTree(c.parametros()));
        vista.put("ritmo_actual", servicio.ritmoActual(c.id()));
        return vista;
    }

    private Map<String, Object> vistaCorta(Indice.Corrida c) {
        Map<String, Object> vista = new LinkedHashMap<>();
        vista.put("id", c.id());
        vista.put("cliente", c.cliente());
        vista.put("modo", c.modo());
        vista.put("en_seco", c.enSeco());
        vista.put("estado", c.estado());
        vista.put("motivo", c.motivo());
        vista.put("iniciada_por", c.iniciadaPor());
        vista.put("inicio", c.inicio());
        vista.put("fin", c.fin());
        vista.put("cursor_move_id", c.cursorMoveId());
        vista.put("contadores", json.readTree(c.contadores()));
        vista.put("error", c.error());
        return vista;
    }

    private Indice.ClienteRegistrado cliente(String codigo) {
        return indice.cliente(codigo)
                .orElseThrow(() -> ErrorDeSolicitud.noEncontrado("No hay un cliente con el código " + codigo));
    }
}
