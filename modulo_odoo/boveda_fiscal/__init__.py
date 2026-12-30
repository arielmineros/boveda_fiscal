from . import controllers
from . import models
from . import wizard


def uninstall_hook(env):
    """Borra los parámetros creados fuera de los datos del módulo (hashes de las llaves)."""
    env['ir.config_parameter'].search([('key', '=like', 'boveda_fiscal.%')]).unlink()
