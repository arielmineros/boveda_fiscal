package bovedafiscal.api.sincronizacion;

import java.util.List;

import bovedafiscal.api.indice.Indice;

/**
 * El modo relaciones: vuelve a leer del almacén el JSON vigente de cada documento del cliente y rehace sus
 * relaciones. Para los documentos guardados antes de que existieran, o si cambia la forma de leerlas. No habla
 * con Odoo.
 */
final class Relacionador {

    private static final int LOTE = 500;

    private final Sincronizador corrida;
    private final Indice indice;
    private final Indice.ClienteRegistrado cliente;
    private final Contadores contadores;

    Relacionador(Sincronizador corrida, Indice indice, Indice.ClienteRegistrado cliente, Contadores contadores) {
        this.corrida = corrida;
        this.indice = indice;
        this.cliente = cliente;
        this.contadores = contadores;
    }

    void reconstruir() {
        contadores.limpiar();
        long despuesDe = 0;
        while (true) {
            List<Indice.JsonVigente> lote = indice.jsonVigentes(cliente.id(), despuesDe, LOTE);
            for (Indice.JsonVigente json : lote) {
                corrida.latido();
                contadores.sumar("json_leidos", 1);
                corrida.guardarRelaciones(json.documentoId(), json.rol(), json.ruta());
                despuesDe = json.id();
            }
            if (lote.size() < LOTE) {
                break;
            }
        }
        indice.resumenRelaciones(cliente.id()).forEach((clave, valor) -> contadores.sumar(clave, valor));
    }
}
