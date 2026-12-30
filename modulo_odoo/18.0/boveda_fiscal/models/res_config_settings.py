from odoo import _, api, fields, models
from odoo.exceptions import ValidationError

from ..lib.consultas import PREFIJO, Boveda, ConfiguracionInvalida, leer_parametros
from ..lib.nucleo import hash_llave, nueva_llave


def _parametro(etiqueta, nombre, ayuda=None):
    return fields.Char(etiqueta, config_parameter=PREFIJO + nombre, help=ayuda)


class ResConfigSettings(models.TransientModel):
    _inherit = 'res.config.settings'

    # Sin valor por defecto a propósito: los iniciales están en data/parametros.xml. Así, dejar un
    # campo vacío en Ajustes significa "no usar" y no "volver al valor por defecto".
    boveda_campo_estado = _parametro("Campo del estado DTE", 'campo_estado')
    boveda_valores_procesado = _parametro(
        "Valores de PROCESADO", 'valores_procesado', "Separados por comas, tal como se guardan en la base.")
    boveda_valores_invalidado = _parametro(
        "Valores de INVALIDADO", 'valores_invalidado', "Separados por comas, tal como se guardan en la base.")
    boveda_campo_codigo = _parametro("Campo del código de generación", 'campo_codigo')
    boveda_campo_control = _parametro("Campo del número de control", 'campo_control')
    boveda_campo_tipo = _parametro("Campo del tipo de DTE", 'campo_tipo')
    boveda_campo_fecha = _parametro(
        "Campo de la fecha de emisión", 'campo_fecha', "Se usa cuando el DTE no trae fecEmi.")
    boveda_campo_json = _parametro(
        "Campo de texto con el JSON", 'campo_json',
        "Opcional. Solo para leer fecEmi sin abrir los archivos; el JSON que se respalda es el adjunto.")
    boveda_aceptar_pruebas = fields.Boolean(
        "Incluir el ambiente de pruebas", config_parameter=PREFIJO + 'aceptar_pruebas',
        help="Entrega también los DTE emitidos en el ambiente 00 de Hacienda. No activar en producción.")

    boveda_dte_json_campos = _parametro("JSON: campos binarios", 'dte_json_campos')
    boveda_dte_json_nombres = _parametro("JSON: nombre del adjunto", 'dte_json_nombres')
    boveda_dte_pdf_campos = _parametro("PDF: campos binarios", 'dte_pdf_campos')
    boveda_dte_pdf_nombres = _parametro("PDF: nombre del adjunto", 'dte_pdf_nombres')
    boveda_campo_evento = _parametro(
        "Campo de texto con el evento de invalidación", 'campo_evento',
        "Si la localización no guarda el evento como archivo. Tiene prioridad sobre los adjuntos.")
    boveda_campo_evento_firma = _parametro(
        "Campo con la firma del evento", 'campo_evento_firma', "Se agrega al JSON como firmaElectronica.")
    boveda_campo_evento_sello = _parametro(
        "Campo con el sello del evento", 'campo_evento_sello', "Se agrega al JSON como selloRecibido.")
    boveda_invalidacion_json_campos = _parametro("JSON de invalidación: campos binarios", 'invalidacion_json_campos')
    boveda_invalidacion_json_nombres = _parametro(
        "JSON de invalidación: nombre del adjunto", 'invalidacion_json_nombres')
    boveda_invalidacion_pdf_campos = _parametro("PDF de invalidación: campos binarios", 'invalidacion_pdf_campos')
    boveda_invalidacion_pdf_nombres = _parametro(
        "PDF de invalidación: nombre del adjunto", 'invalidacion_pdf_nombres')

    boveda_invalidacion_pdf_correo = _parametro(
        "PDF de invalidación: nombre en el correo", 'invalidacion_pdf_correo',
        "Solo cuentan los correos enviados después de la hora del evento de invalidación.")

    boveda_llave_creada = fields.Char("Llave vigente desde", compute='_compute_boveda_llave')
    boveda_hay_llave_anterior = fields.Boolean("Acepta la llave anterior", compute='_compute_boveda_llave')

    @api.depends_context('uid')
    def _compute_boveda_llave(self):
        leer = self.env['ir.config_parameter'].sudo().get_param
        self.boveda_llave_creada = leer(PREFIJO + 'llave_hash') and leer(PREFIJO + 'llave_creada')
        self.boveda_hay_llave_anterior = bool(leer(PREFIJO + 'llave_anterior_hash'))

    def set_values(self):
        antes = leer_parametros(self.env)
        super().set_values()
        # solo si cambió algo de la bóveda: guardar otros ajustes no debe fallar por este módulo
        if leer_parametros(self.env) != antes:
            try:
                Boveda(self.env)
            except ConfiguracionInvalida as e:
                raise ValidationError(_("Configuración de la Bóveda Fiscal: %s", e)) from e

    # Sin sudo: set_param exige los permisos de administrador a quien llama.
    def action_boveda_generar_llave(self):
        """Crea una llave nueva y deja la actual como anterior, para rotar sin cortar el servicio."""
        parametros = self.env['ir.config_parameter']
        llave = nueva_llave()
        parametros.set_param(PREFIJO + 'llave_anterior_hash', parametros.get_param(PREFIJO + 'llave_hash'))
        parametros.set_param(PREFIJO + 'llave_hash', hash_llave(llave))
        parametros.set_param(PREFIJO + 'llave_creada', fields.Datetime.to_string(fields.Datetime.now()) + ' UTC')
        return {
            'type': 'ir.actions.act_window',
            'name': _("Llave de API de la Bóveda Fiscal"),
            'res_model': 'boveda_fiscal.llave',
            'view_mode': 'form',
            'target': 'new',
            'context': {'default_llave': llave},
        }

    def action_boveda_retirar_llave_anterior(self):
        self.env['ir.config_parameter'].set_param(PREFIJO + 'llave_anterior_hash', False)
        return {'type': 'ir.actions.client', 'tag': 'reload'}
