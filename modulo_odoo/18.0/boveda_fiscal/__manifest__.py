{
    'name': "Bóveda Fiscal",
    'summary': "Expone en solo lectura el último JSON y PDF de cada DTE para respaldarlos en la bóveda",
    'description': """
Rutas GET de solo lectura bajo /boveda/v1 con las que la API central de la Bóveda Fiscal lista los
DTE procesados o invalidados y descarga los archivos que Odoo ya generó. No hereda ni modifica
account.move y no genera documentos. Ver README.md.
""",
    'author': "RG Ingenieros",
    'website': "https://rgingenierossv.com/",
    'category': 'Accounting/Localizations/EDI',
    'version': '18.0.1.1.0',
    'license': 'LGPL-3',
    'depends': ['account'],
    'data': [
        'security/ir.model.access.csv',
        'data/parametros.xml',
        'data/usuario_tecnico.xml',
        'wizard/llave_views.xml',
        'views/res_config_settings_views.xml',
    ],
    'uninstall_hook': 'uninstall_hook',
}
