import { useState } from 'react'
import { pedir } from './api.js'

/** El usuario con el que la empresa entra a consultar sus documentos. */
export default function AccesoEmpresa({ token, empresa, alCambiar }) {
  const [usuario, setUsuario] = useState(empresa.usuario ?? '')
  const [actual, setActual] = useState(empresa.usuario)
  const [clave, setClave] = useState('')
  const [mensaje, setMensaje] = useState('')
  const [error, setError] = useState('')
  const ruta = `/clientes/${empresa.codigo}/usuario`

  async function enviar(opciones, nuevo, aviso) {
    setError('')
    setMensaje('')
    try {
      await pedir(token, ruta, opciones)
      setActual(nuevo)
      setUsuario(nuevo ?? '')
      setClave('')
      setMensaje(aviso)
      alCambiar()
    } catch (e) {
      setError(e.message)
    }
  }

  function guardar(evento) {
    evento.preventDefault()
    const nombre = usuario.trim().toLowerCase()
    enviar({ method: 'PUT', body: JSON.stringify({ usuario: nombre, clave }) }, nombre, 'Acceso guardado')
  }

  function quitar() {
    if (window.confirm(`¿Quitar el acceso de ${actual}? Ya no podrá consultar los documentos.`)) {
      enviar({ method: 'DELETE' }, null, 'Acceso quitado')
    }
  }

  return (
    <form className="tarjeta formulario-empresa" onSubmit={guardar}>
      <div className="formulario-cabecera">
        <h2>Acceso de la empresa</h2>
        <p className="texto-secundario">
          {actual ? `Entra con el usuario "${actual}".` : 'Todavía no tiene usuario.'} Solo puede consultar y descargar
          sus documentos.
        </p>
      </div>
      <label>
        Usuario
        <input value={usuario} onChange={(e) => setUsuario(e.target.value)} required minLength="3" autoComplete="off" />
      </label>
      <label>
        {actual ? 'Nueva contraseña' : 'Contraseña'}
        <input
          type="password"
          value={clave}
          onChange={(e) => setClave(e.target.value)}
          required
          minLength="10"
          autoComplete="new-password"
        />
        <small>Al menos 10 caracteres. No se puede volver a ver: anótela antes de guardar.</small>
      </label>
      {error && <p className="error" role="alert">{error}</p>}
      {mensaje && <p role="status">{mensaje}</p>}
      <div className="botones">
        <button className="boton-principal">Guardar acceso</button>
        {actual && <button type="button" className="secundario" onClick={quitar}>Quitar acceso</button>}
      </div>
    </form>
  )
}
