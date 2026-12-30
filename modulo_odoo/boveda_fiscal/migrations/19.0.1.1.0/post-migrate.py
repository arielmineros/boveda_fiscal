"""Al actualizar, data/parametros.xml no crea parámetros nuevos (forcecreate="0"). Sin estos, los
archivos de invalidación no saldrían en el listado, y tampoco como anomalía."""
NUEVOS = {
    'campo_evento': 'reversion_json',
    'campo_evento_firma': 'reversion_firmado',
    'campo_evento_sello': 'reversion_sello',
    'invalidacion_pdf_correo': '{numero_control}.pdf',
}


def migrate(cr, version):
    cr.execute("SELECT 1 FROM information_schema.columns WHERE table_name = 'account_move' AND column_name = 'reversion_json'")
    if not cr.fetchone():
        return
    for nombre, valor in NUEVOS.items():
        cr.execute("INSERT INTO ir_config_parameter (key, value) VALUES (%s, %s) ON CONFLICT (key) DO NOTHING",
                   ['boveda_fiscal.' + nombre, valor])
