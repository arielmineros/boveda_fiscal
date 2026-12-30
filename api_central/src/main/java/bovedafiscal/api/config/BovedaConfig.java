package bovedafiscal.api.config;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import bovedafiscal.api.almacen.AlmacenDisco;
import bovedafiscal.api.almacen.AlmacenDocumentos;
import bovedafiscal.api.almacen.AlmacenS3;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

@Configuration(proxyBeanMethods = false)
public class BovedaConfig {

    private static final Logger log = LoggerFactory.getLogger(BovedaConfig.class);

    /** Disco o S3, según {@code boveda.almacen.tipo}. Con S3, si el bucket no es el esperado no arranca. */
    @Bean
    AlmacenDocumentos almacenDocumentos(BovedaProperties props) {
        BovedaProperties.Almacen conf = props.almacen();
        if (!conf.enS3()) {
            return new AlmacenDisco(Path.of(conf.raiz()));
        }
        BovedaProperties.S3 s3 = conf.s3();
        if (s3.bucket().isBlank() || s3.retencion().isBlank()) {
            throw new IllegalStateException("Con boveda.almacen.tipo=s3 hacen falta s3.bucket y s3.retencion "
                    + "(GOVERNANCE o COMPLIANCE)");
        }
        AlmacenS3 almacen = new AlmacenS3(clienteS3(s3), s3.bucket().strip());
        log.info("Almacén en s3://{} ({})", s3.bucket().strip(), almacen.comprobar(s3.retencion().strip().toUpperCase()));
        return almacen;
    }

    private static S3Client clienteS3(BovedaProperties.S3 conf) {
        S3ClientBuilder s3 = S3Client.builder()
                .region(Region.of(conf.region().strip()))
                // al leer, quien compara el SHA-256 es la bóveda, contra su índice
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        if (!conf.endpoint().isBlank()) {
            s3.endpointOverride(URI.create(conf.endpoint().strip())).forcePathStyle(true);
        }
        return s3.build();
    }

    /** Sin seguir redirecciones: una redirección de Odoo es un error de configuración, no un archivo. */
    @Bean
    HttpClient clienteHttp() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }
}
