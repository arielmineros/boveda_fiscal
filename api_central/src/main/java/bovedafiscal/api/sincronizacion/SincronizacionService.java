package bovedafiscal.api.sincronizacion;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import bovedafiscal.api.almacen.AlmacenDisco;
import bovedafiscal.api.almacen.AlmacenDocumentos;
import bovedafiscal.api.config.BovedaProperties;
import bovedafiscal.api.config.CifradoLlaves;
import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.modulo.ClienteModulo;
import jakarta.annotation.PreDestroy;
import tools.jackson.databind.json.JsonMapper;

/** Lanza, pausa y reanuda corridas. Cada una corre en su propio hilo, con el candado de su cliente tomado. */
@Service
public class SincronizacionService {

    private static final Logger log = LoggerFactory.getLogger(SincronizacionService.class);

    /** Lo que se pide desde la API de administración o desde la programación. */
    public record Solicitud(
            String modo, LocalDate desde, LocalDate hasta, String codigoGeneracion, Integer maxArchivos,
            Boolean enSeco) {

        public static Solicitud de(String modo) {
            return new Solicitud(modo, null, null, null, null, null);
        }
    }

    private record Ejecucion(long clienteId, AtomicReference<String> parada, Ritmo ritmo) {
    }

    private final Indice indice;
    private final DataSource datos;
    private final Environment entorno;
    private final CifradoLlaves cifrado;
    private final HttpClient http;
    private final BovedaProperties.Sincronizacion conf;
    private final Sincronizador.Dependencias dependencias;
    private final ExecutorService hilos = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<Long, Ejecucion> enCurso = new ConcurrentHashMap<>();

    public SincronizacionService(Indice indice, AlmacenDocumentos almacen, TransactionTemplate tx, JsonMapper json,
                                 DataSource datos, Environment entorno, HttpClient http, BovedaProperties props,
                                 CifradoLlaves cifrado) {
        this.cifrado = cifrado;
        this.indice = indice;
        this.datos = datos;
        this.entorno = entorno;
        this.http = http;
        this.conf = props.sincronizacion();
        this.dependencias = new Sincronizador.Dependencias(indice, almacen,
                almacen.deposito() == null ? null : disco(props.almacen().raiz()), tx, json, conf);
    }

    /** El disco de donde copiar, si existe: en producción puede no haberlo. */
    private static AlmacenDocumentos disco(String raiz) {
        Path carpeta = Path.of(raiz);
        return Files.isDirectory(carpeta) ? new AlmacenDisco(carpeta) : null;
    }

    public Indice.Corrida lanzar(String codigoCliente, Solicitud solicitud, String iniciadaPor, boolean respetarVentana) {
        Indice.ClienteRegistrado cliente = indice.cliente(codigoCliente)
                .orElseThrow(() -> ErrorDeSolicitud.noEncontrado("No hay un cliente con el código " + codigoCliente));
        if (!cliente.activo()) {
            throw ErrorDeSolicitud.invalida("El cliente " + codigoCliente + " está inactivo");
        }
        Parametros parametros = validar(cliente, solicitud, respetarVentana);
        llave(cliente);
        Candado candado = tomarCandado(cliente);
        try {
            indice.interrumpirHuerfanas(cliente.id());
            long id = indice.crearCorrida(cliente.id(), parametros.modo(), parametros.enSeco(),
                    dependencias.json().writeValueAsString(parametros), iniciadaPor);
            iniciar(id, cliente, parametros, null, new Contadores(), candado);
            return indice.corrida(id).orElseThrow();
        } catch (RuntimeException e) {
            candado.soltar();
            throw e;
        }
    }

    public Indice.Corrida pausar(long corridaId) {
        Ejecucion ejecucion = enCurso.get(corridaId);
        if (ejecucion == null) {
            throw ErrorDeSolicitud.conflicto("La corrida " + corridaId + " no está en curso");
        }
        ejecucion.parada().set("pausa");
        return corrida(corridaId);
    }

    /** Sigue una corrida pausada, detenida, fallida o interrumpida desde donde quedó, con los mismos parámetros. */
    public Indice.Corrida reanudar(long corridaId) {
        Indice.Corrida corrida = corrida(corridaId);
        if (enCurso.containsKey(corridaId)) {
            throw ErrorDeSolicitud.conflicto("La corrida " + corridaId + " ya está en curso");
        }
        Indice.ClienteRegistrado cliente = indice.cliente(corrida.cliente()).orElseThrow();
        llave(cliente);
        Candado candado = tomarCandado(cliente);
        try {
            indice.interrumpirHuerfanas(cliente.id());
            if (!indice.reabrirCorrida(corridaId)) {
                throw ErrorDeSolicitud.conflicto("Solo se reanuda una corrida pausada, detenida, fallida o "
                        + "interrumpida; la " + corridaId + " está " + corrida.estado());
            }
            Parametros parametros = dependencias.json().readValue(corrida.parametros(), Parametros.class);
            iniciar(corridaId, cliente, parametros, corrida.cursorMoveId(),
                    Contadores.de(dependencias.json(), corrida.contadores()), candado);
            return corrida(corridaId);
        } catch (RuntimeException e) {
            candado.soltar();
            throw e;
        }
    }

    public Indice.Corrida corrida(long corridaId) {
        return indice.corrida(corridaId)
                .orElseThrow(() -> ErrorDeSolicitud.noEncontrado("No hay una corrida " + corridaId));
    }

    public boolean enCurso(long clienteId) {
        return enCurso.values().stream().anyMatch(e -> e.clienteId() == clienteId);
    }

    /** Archivos por segundo de una corrida en curso, o null. */
    public Double ritmoActual(long corridaId) {
        Ejecucion ejecucion = enCurso.get(corridaId);
        return ejecucion == null ? null : ejecucion.ritmo().actual();
    }

    /** Al apagar: cada corrida anota dónde quedó y para. */
    @PreDestroy
    void apagar() throws InterruptedException {
        enCurso.values().forEach(e -> e.parada().set("apagado"));
        hilos.shutdown();
        if (!hilos.awaitTermination(30, TimeUnit.SECONDS)) {
            hilos.shutdownNow();
        }
    }

    private void iniciar(long corridaId, Indice.ClienteRegistrado cliente, Parametros parametros, Long cursor,
                         Contadores contadores, Candado candado) {
        Ventana ventana = Ventana.de(cliente.ventanaInicio(), cliente.ventanaFin(), cliente.zonaHoraria());
        // una corrida manual en horario de oficina usa una parte del ritmo nocturno
        double factor = parametros.respetarVentana() || ventana.contiene(Instant.now()) ? 1 : conf.factorFueraDeVentana();
        Ritmo ritmo = new Ritmo(cliente.ritmoMaximo().doubleValue() * factor, conf.latenciaLenta());
        ClienteModulo modulo = new ClienteModulo(cliente.urlBase(), llave(cliente), http, dependencias.json(),
                conf.tiempoDeEspera());
        AtomicReference<String> parada = new AtomicReference<>();
        Sincronizador sincronizador = new Sincronizador(dependencias, cliente, modulo, corridaId, parametros, cursor,
                contadores, ritmo, ventana, parada);
        enCurso.put(corridaId, new Ejecucion(cliente.id(), parada, ritmo));
        log.info("Corrida {} ({}, {}{}): empieza a {}/s{}", corridaId, cliente.codigo(), parametros.modo(),
                parametros.enSeco() ? ", en seco" : "", ritmo.actual(),
                parametros.maxArchivos() > 0 ? ", hasta " + parametros.maxArchivos() + " archivos" : "");
        hilos.execute(() -> {
            try {
                sincronizador.ejecutar();
            } finally {
                enCurso.remove(corridaId);
                candado.soltar();
            }
        });
    }

    private Parametros validar(Indice.ClienteRegistrado cliente, Solicitud s, boolean respetarVentana) {
        String modo = Objects.requireNonNullElse(s.modo(), "").strip().toLowerCase();
        boolean enSeco = Boolean.TRUE.equals(s.enSeco());
        int maxArchivos = s.maxArchivos() == null ? conf.maxArchivos() : s.maxArchivos();
        if (maxArchivos < 0) {
            throw ErrorDeSolicitud.invalida("max_archivos no puede ser negativo");
        }
        var checkpoint = indice.checkpoint(cliente.id());
        switch (modo) {
            case Parametros.INICIAL -> {
                if (!enSeco && checkpoint.isPresent() && checkpoint.get().inicialTerminada()) {
                    throw ErrorDeSolicitud.conflicto("La carga inicial de " + cliente.codigo()
                            + " ya terminó: use el modo incremental");
                }
            }
            case Parametros.INCREMENTAL -> {
                if (checkpoint.isEmpty() || !checkpoint.get().inicialTerminada()) {
                    throw ErrorDeSolicitud.conflicto("Falta terminar la carga inicial de " + cliente.codigo());
                }
            }
            case Parametros.RANGO -> {
                if (s.desde() == null || s.hasta() == null || s.desde().isAfter(s.hasta())) {
                    throw ErrorDeSolicitud.invalida("El modo rango necesita desde y hasta (AAAA-MM-DD), desde <= hasta");
                }
            }
            case Parametros.DOCUMENTO -> {
                if (s.codigoGeneracion() == null || s.codigoGeneracion().isBlank()) {
                    throw ErrorDeSolicitud.invalida("El modo documento necesita codigo_generacion");
                }
            }
            case Parametros.VERIFICAR, Parametros.RELACIONES -> {
                if (enSeco) {
                    throw ErrorDeSolicitud.invalida("El modo " + modo + " no lleva en_seco: nunca descarga nada");
                }
                maxArchivos = 0;
            }
            case Parametros.COPIAR -> {
                if (enSeco) {
                    throw ErrorDeSolicitud.invalida("El modo copiar no lleva en_seco");
                }
                if (dependencias.disco() == null) {
                    throw ErrorDeSolicitud.invalida("El modo copiar pasa el disco a S3: necesita "
                            + "boveda.almacen.tipo=s3 y la carpeta boveda.almacen.raiz");
                }
            }
            default -> throw ErrorDeSolicitud.invalida(
                    "modo debe ser inicial, incremental, rango, documento, verificar, relaciones o copiar; llegó '" + s.modo() + "'");
        }
        return new Parametros(modo, s.desde(), s.hasta(), s.codigoGeneracion(), maxArchivos, enSeco,
                respetarVentana, null, null, null, null);
    }

    private Candado tomarCandado(Indice.ClienteRegistrado cliente) {
        return Candado.tomar(datos, cliente.id()).orElseThrow(() -> ErrorDeSolicitud.conflicto(
                "Ya hay una sincronización en curso para " + cliente.codigo()));
    }

    /** La escrita en la web, cifrada en la base; si no hay, la de la variable de entorno que nombra llave_ref. */
    private String llave(Indice.ClienteRegistrado cliente) {
        if (cliente.llaveCifrada() != null) {
            return cifrado.descifrar(cliente.codigo(), cliente.llaveCifrada());
        }
        String llave = cliente.llaveRef() == null ? null : entorno.getProperty(cliente.llaveRef());
        if (llave == null || llave.isBlank()) {
            throw ErrorDeSolicitud.invalida("No hay llave de API para " + cliente.codigo() + ": defina la variable "
                    + cliente.llaveRef());
        }
        return llave.strip();
    }
}
