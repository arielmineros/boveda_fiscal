package bovedafiscal.api.sincronizacion;

import java.util.Map;
import java.util.TreeMap;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Los números de una corrida, guardados en {@code corrida.contadores}. Se acumulan al reanudar. */
final class Contadores {

    private final Map<String, Long> valores = new TreeMap<>();

    static Contadores de(JsonMapper json, String guardados) {
        Contadores contadores = new Contadores();
        if (guardados != null && !guardados.isBlank()) {
            contadores.valores.putAll(json.readValue(guardados, new TypeReference<Map<String, Long>>() { }));
        }
        return contadores;
    }

    void sumar(String clave, long cantidad) {
        valores.merge(clave, cantidad, Long::sum);
    }

    void limpiar() {
        valores.clear();
    }

    long valor(String clave) {
        return valores.getOrDefault(clave, 0L);
    }

    String json(JsonMapper json) {
        return json.writeValueAsString(valores);
    }
}
