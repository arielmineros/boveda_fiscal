package bovedafiscal.api.web;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.NoSuchFileException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import bovedafiscal.api.almacen.AlmacenDocumentos;
import bovedafiscal.api.indice.Indice;
import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;

/** Lectura de los documentos de una empresa; la usan el administrador y el usuario de la empresa. */
@Component
public class Consultas {

    private final Indice indice;
    private final AlmacenDocumentos almacen;

    public Consultas(Indice indice, AlmacenDocumentos almacen) {
        this.indice = indice;
        this.almacen = almacen;
    }

    /**
     * Por código de generación (también el del evento de invalidación), parte del número de control o fechas, con sus
     * archivos y relaciones: {@code relaciones} son los documentos que cita su JSON y {@code relacionado_por} los que
     * lo citan a él.
     */
    public List<Map<String, Object>> documentos(long clienteId, String codigoGeneracion, String numeroControl,
                                                LocalDate desde, LocalDate hasta, int pagina, int limite) {
        int porPagina = Math.clamp(limite, 1, 200);
        return indice.buscarDocumentos(clienteId, vacioANull(codigoGeneracion), vacioANull(numeroControl), desde,
                        hasta, porPagina, (long) (Math.max(pagina, 1) - 1) * porPagina).stream()
                .map(documento -> {
                    long id = ((Number) documento.get("id")).longValue();
                    Map<String, Object> vista = new LinkedHashMap<>(documento);
                    vista.put("archivos", indice.archivos(id));
                    vista.put("relaciones", indice.relacionesDe(id));
                    vista.put("relacionado_por", indice.relacionadoPor(clienteId,
                            (String) documento.get("codigo_generacion")));
                    return vista;
                }).toList();
    }

    public ResponseEntity<InputStreamResource> archivo(long clienteId, long id) throws IOException {
        Indice.ArchivoParaLeer archivo = indice.archivoParaLeer(clienteId, id, almacen.deposito())
                .orElseThrow(() -> ErrorDeSolicitud.noEncontrado("Ese cliente no tiene un archivo con el id " + id));
        InputStream contenido;
        try {
            contenido = almacen.abrir(archivo.ruta(), archivo.versionId());
        } catch (FileNotFoundException | NoSuchFileException e) {
            throw ErrorDeSolicitud.noEncontrado("Está en el índice pero no en el almacén: " + archivo.ruta());
        }
        String nombre = archivo.ruta().substring(archivo.ruta().lastIndexOf('/') + 1);
        return ResponseEntity.ok()
                .contentType(nombre.endsWith(".pdf") ? MediaType.APPLICATION_PDF : MediaType.APPLICATION_JSON)
                .contentLength(archivo.tamano())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(nombre).build().toString())
                .cacheControl(CacheControl.noStore())
                .body(new InputStreamResource(contenido));
    }

    private static String vacioANull(String texto) {
        return texto == null || texto.isBlank() ? null : texto.strip();
    }
}
