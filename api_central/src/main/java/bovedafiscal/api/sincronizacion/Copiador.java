package bovedafiscal.api.sincronizacion;

import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import bovedafiscal.api.almacen.AlmacenDocumentos;
import bovedafiscal.api.almacen.Hashes;
import bovedafiscal.api.indice.Indice;

/**
 * El modo copiar: sube al bucket lo que está en disco y todavía no tiene copia ahí. Antes de subir recalcula el
 * SHA-256 y lo compara con el índice; lo que no cuadra no se sube y queda como diferencia. No habla con Odoo ni
 * cambia el disco. Se puede cortar y repetir: lo ya copiado no vuelve a subir.
 */
final class Copiador {

    private static final int LOTE = 500;

    private final Sincronizador corrida;
    private final Indice indice;
    private final AlmacenDocumentos disco;
    private final AlmacenDocumentos s3;
    private final Indice.ClienteRegistrado cliente;
    private final long corridaId;
    private final Contadores contadores;

    Copiador(Sincronizador corrida, Indice indice, AlmacenDocumentos disco, AlmacenDocumentos s3,
             Indice.ClienteRegistrado cliente, long corridaId, Contadores contadores) {
        this.corrida = corrida;
        this.indice = indice;
        this.disco = disco;
        this.s3 = s3;
        this.cliente = cliente;
        this.corridaId = corridaId;
        this.contadores = contadores;
    }

    /** Devuelve false si paró por {@code maximo} (0 = sin límite). */
    boolean copiar(int maximo) throws IOException {
        contadores.limpiar();
        indice.borrarDiferencias(corridaId);
        // las versiones anteriores primero: en S3 la vigente es la última que se sube
        return copiar(false, maximo) && copiar(true, maximo);
    }

    private boolean copiar(boolean vigentes, int maximo) throws IOException {
        long despuesDe = 0;
        while (true) {
            List<Indice.ArchivoPorCopiar> lote =
                    indice.archivosPorCopiar(cliente.id(), s3.deposito(), vigentes, despuesDe, LOTE);
            for (Indice.ArchivoPorCopiar archivo : lote) {
                corrida.latido();
                if (maximo > 0 && contadores.valor("archivos_copiados") >= maximo) {
                    return false;
                }
                copiar(archivo);
                despuesDe = archivo.id();
            }
            if (lote.size() < LOTE) {
                return true;
            }
        }
    }

    private void copiar(Indice.ArchivoPorCopiar a) throws IOException {
        if (!disco.existe(a.ruta(), null)) {
            problema("archivo_ausente", a, "Está en el índice, pero no en el disco");
            return;
        }
        Path temporal = s3.archivoTemporal();
        try {
            try (InputStream contenido = disco.abrir(a.ruta())) {
                Files.copy(contenido, temporal, REPLACE_EXISTING);
            }
            String sha256 = Hashes.sha256(temporal);
            if (!sha256.equals(a.sha256())) {
                problema("sha256_distinto", a, "El índice dice " + a.sha256() + " y el archivo da " + sha256);
                return;
            }
            AlmacenDocumentos.Guardado guardado = s3.guardar(a.ruta(), temporal, sha256);
            if (!a.vigente()) {
                // si la vigente ya estaba en S3, quedó debajo de esta: se vuelve a subir al final
                indice.olvidarCopiaVigente(a.documentoId(), a.rol(), s3.deposito());
            }
            indice.anotarCopia(a.id(), s3.deposito(), guardado.versionId());
            contadores.sumar("archivos_copiados", 1);
            contadores.sumar("bytes_copiados", a.tamano());
        } finally {
            Files.deleteIfExists(temporal);
        }
    }

    private void problema(String tipo, Indice.ArchivoPorCopiar a, String detalle) {
        contadores.sumar("archivos_con_problema", 1);
        indice.anotarDiferencia(corridaId, tipo, a.odooMoveId(), a.codigoGeneracion(), a.rol(), a.ruta(), detalle);
    }
}
