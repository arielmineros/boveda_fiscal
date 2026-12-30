package bovedafiscal.api.config;

import java.net.URI;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import bovedafiscal.api.indice.Indice;

/** Al arrancar, registra en la base los clientes de {@code boveda.clientes}. Si alguno está mal, no arranca. */
@Component
@Order(0)
public class RegistroClientes implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RegistroClientes.class);
    private static final Pattern CODIGO = Pattern.compile("[a-z0-9][a-z0-9_-]{0,39}");

    private final BovedaProperties props;
    private final Indice indice;

    public RegistroClientes(BovedaProperties props, Indice indice) {
        this.props = props;
        this.indice = indice;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (BovedaProperties.Cliente cliente : props.clientes()) {
            if (cliente.codigo() == null || cliente.codigo().isBlank()) {
                // ambiente de pruebas: el segundo cliente es opcional y queda sin código si no se llena en .env
                continue;
            }
            List<String> problemas = revisar(cliente);
            if (!problemas.isEmpty()) {
                throw new IllegalStateException("El cliente '" + cliente.codigo() + "' está mal configurado: "
                        + String.join("; ", problemas));
            }
            indice.registrar(cliente);
            log.info("Cliente {} registrado: {} (ventana {}-{} {}, {} archivos/s)", cliente.codigo(), cliente.url(),
                    cliente.ventanaInicio(), cliente.ventanaFin(), cliente.zonaHoraria(), cliente.ritmo());
        }
    }

    static List<String> revisar(BovedaProperties.Cliente c) {
        List<String> problemas = new ArrayList<>();
        if (c.codigo() == null || !CODIGO.matcher(c.codigo()).matches()) {
            problemas.add("el código debe ser de minúsculas, números, - o _ (hasta 40)");
        }
        try {
            URI url = URI.create(c.url() == null ? "" : c.url().strip());
            if (!"http".equals(url.getScheme()) && !"https".equals(url.getScheme()) || url.getHost() == null) {
                problemas.add("falta la URL del Odoo (http:// o https://)");
            }
        } catch (IllegalArgumentException e) {
            problemas.add("la URL del Odoo no es válida: " + c.url());
        }
        if (c.llaveRef() == null || c.llaveRef().isBlank()) {
            problemas.add("falta llave-ref (el nombre de la variable con la llave de API)");
        }
        try {
            LocalTime.parse(c.ventanaInicio());
            LocalTime.parse(c.ventanaFin());
            ZoneId.of(c.zonaHoraria());
        } catch (RuntimeException e) {
            problemas.add("ventana u zona horaria inválida: " + e.getMessage());
        }
        if (c.ritmo() == null || c.ritmo().signum() <= 0) {
            problemas.add("el ritmo debe ser mayor que 0");
        }
        if (c.lote() < 1 || c.lote() > 200) {
            problemas.add("el lote va de 1 a 200");
        }
        return problemas;
    }
}
