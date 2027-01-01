import { useState } from 'react'
import { pedir } from './api.js'

export default function Formulario({ token, empresa, alCancelar, alGuardar }) {
  const [datos, setDatos] = useState({
    codigo: empresa?.codigo ?? '',
    nombre: empresa?.nombre ?? '',
    url: empresa?.url ?? '',
    llave: '',
    ventana_inicio: empresa?.ventana_inicio ?? '22:00',
    ventana_fin: empresa?.ventana_fin ?? '05:00',
    programada: empresa?.programada ?? false
  })
  const [error, setError] = useState('')
  const [guardando, setGuardando] = useState(false)

  const campo = (nombre) => ({
    value: datos[nombre],
    onChange: (e) => setDatos({ ...datos, [nombre]: e.target.value })
  })

  async function guardar(evento) {
    evento.preventDefault()
    setGuardando(true)
    try {
      await pedir(token, empresa ? `/clientes/${empresa.codigo}` : '/clientes', {
        method: empresa ? 'PUT' : 'POST',
        body: JSON.stringify(datos)
      })
      alGuardar()
    } catch (e) {
      setError(e.message)
      setGuardando(false)
    }
  }

  return (
    <form className="tarjeta formulario-empresa" onSubmit={guardar}>
      <div className="formulario-cabecera">
        <p className="sobrelinea">{empresa ? 'CONFIGURACIÓN' : 'NUEVA CONEXIÓN'}</p>
        <h2>{empresa ? `Editar ${empresa.nombre}` : 'Agregar empresa'}</h2>
        <p className="texto-secundario">Completa los datos para configurar la conexión y su sincronización.</p>
      </div>

      {!empresa && (
        <label>
          Código
          <input {...campo('codigo')} required pattern="[a-z0-9][a-z0-9_\-]{0,39}" placeholder="mi-empresa" />
          <small>Minúsculas, números, - o _. Es la carpeta en S3 y no se puede cambiar.</small>
        </label>
      )}
      <label>
        Nombre
        <input {...campo('nombre')} required />
      </label>
      <label>
        Dirección de Odoo
        <input {...campo('url')} type="url" required placeholder="https://odoo.miempresa.com" />
      </label>
      <label>
        Llave de la empresa
        <input {...campo('llave')} type="password" autoComplete="new-password" required={!empresa} />
        <small>
          Se genera en Odoo, en Ajustes &gt; Bóveda Fiscal.
          {empresa && ' Déjela vacía para conservar la actual.'}
        </small>
      </label>

      <fieldset>
        <legend>Horario (hora de El Salvador)</legend>
        <label className="casilla">
          <input
            type="checkbox"
            checked={datos.programada}
            onChange={(e) => setDatos({ ...datos, programada: e.target.checked })}
          />
          Sincronizar automáticamente
        </label>
        <div className="horas">
          <label>
            Desde
            <input {...campo('ventana_inicio')} type="time" required />
          </label>
          <label>
            Hasta
            <input {...campo('ventana_fin')} type="time" required />
          </label>
        </div>
        <small>Si "hasta" es menor que "desde", el horario cruza la medianoche. Iguales = todo el día.</small>
      </fieldset>

      {error && <p className="error">{error}</p>}
      <div className="botones acciones-formulario">
        <button className="boton-principal" disabled={guardando}>{guardando ? 'Guardando…' : 'Guardar cambios'}</button>
        <button type="button" className="secundario" onClick={alCancelar}>Cancelar</button>
      </div>
    </form>
  )
}
