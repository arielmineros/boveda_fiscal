package bovedafiscal.api.config;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Todo lo que se configura en {@code boveda.*}. */
@ConfigurationProperties("boveda")
public record BovedaProperties(
        @DefaultValue Almacen almacen,
        @DefaultValue Admin admin,
        @DefaultValue Sincronizacion sincronizacion,
        @DefaultValue Programacion programacion,
        @DefaultValue Pruebas pruebas,
        List<Cliente> clientes) {

    public BovedaProperties {
        clientes = clientes == null ? List.of() : List.copyOf(clientes);
    }

    /**
     * @param tipo disco o s3
     * @param raiz carpeta donde se guardan los archivos; con s3, de donde los toma el modo copiar
     */
    public record Almacen(
            @DefaultValue("disco") String tipo,
            @DefaultValue("/var/lib/boveda/almacen") String raiz,
            @DefaultValue S3 s3) {

        public boolean enS3() {
            return switch (tipo.strip().toLowerCase()) {
                case "s3" -> true;
                case "disco" -> false;
                default -> throw new IllegalStateException("boveda.almacen.tipo debe ser disco o s3; dice " + tipo);
            };
        }
    }

    /**
     * Las credenciales no van aquí: son las del rol de la EC2, o las variables AWS_* en una PC.
     *
     * @param retencion la que debe tener el bucket, GOVERNANCE o COMPLIANCE; si no coincide, la API no arranca
     * @param endpoint solo para un S3 simulado
     */
    public record S3(
            @DefaultValue("") String bucket,
            @DefaultValue("us-east-1") String region,
            @DefaultValue("") String retencion,
            @DefaultValue("") String endpoint) {
    }

    /**
     * @param token para usar /api/admin desde scripts; vacío = no sirve ningún token
     * @param usuario y {@code clave} con los que el administrador entra a la web; sin clave no puede entrar
     */
    public record Admin(@DefaultValue("") String token, @DefaultValue("") String claveMaestra,
                        @DefaultValue("admin") String usuario, @DefaultValue("") String clave) {
    }

    /**
     * @param maxArchivos archivos que descarga cada corrida como máximo, salvo que la corrida diga otro; 0 = sin límite
     * @param traslape cuánto antes de la marca de agua revisa el incremental
     * @param latenciaLenta si una respuesta de Odoo tarda más que esto, se baja el ritmo
     * @param reintentos reintentos ante errores de red o de Odoo ocupado
     * @param tiempoDeEspera de cada petición a Odoo
     * @param factorFueraDeVentana multiplica el ritmo de las corridas manuales fuera de la ventana nocturna
     */
    public record Sincronizacion(
            @DefaultValue("0") int maxArchivos,
            @DefaultValue("48h") Duration traslape,
            @DefaultValue("3s") Duration latenciaLenta,
            @DefaultValue("3") int reintentos,
            @DefaultValue("120s") Duration tiempoDeEspera,
            @DefaultValue("0.5") double factorFueraDeVentana) {
    }

    /** @param activa si se lanzan solas las corridas de la ventana nocturna */
    public record Programacion(@DefaultValue("true") boolean activa) {
    }

    /** @param sincronizarAlIniciar lanza una corrida por cliente al arrancar (ambiente de pruebas) */
    public record Pruebas(@DefaultValue("false") boolean sincronizarAlIniciar) {
    }

    /**
     * Un cliente y cómo hablarle a su Odoo. Se registra (o actualiza) en la base al arrancar.
     *
     * @param codigo primera carpeta de la ruta en el almacén; no se puede cambiar después
     * @param url dirección del Odoo, sin /boveda
     * @param llaveRef nombre de la variable de entorno (o del secreto) que tiene la llave de API
     * @param ventanaInicio hora local HH:MM
     * @param ventanaFin hora local HH:MM; si es menor que el inicio, la ventana cruza la medianoche
     * @param ritmo archivos por segundo como máximo
     * @param lote documentos por página (1 a 200)
     */
    public record Cliente(
            String codigo,
            String nombre,
            String nit,
            String url,
            String llaveRef,
            @DefaultValue("22:00") String ventanaInicio,
            @DefaultValue("05:00") String ventanaFin,
            @DefaultValue("America/El_Salvador") String zonaHoraria,
            @DefaultValue("3") BigDecimal ritmo,
            @DefaultValue("200") int lote,
            @DefaultValue("true") boolean activo,
            @DefaultValue("false") boolean programada) {
    }
}
