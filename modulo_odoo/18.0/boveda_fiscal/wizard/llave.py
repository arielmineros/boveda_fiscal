from odoo import fields, models


class BovedaFiscalLlave(models.TransientModel):
    _name = 'boveda_fiscal.llave'
    _description = "Llave de API recién creada"

    # no se guarda: llega en el contexto de la acción y solo se muestra una vez
    llave = fields.Char(store=False, readonly=True)
