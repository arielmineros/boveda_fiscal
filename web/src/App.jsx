import { useCallback, useEffect, useState } from 'react'
import { pedir } from './api.js'
import Documentos from './Documentos.jsx'
import Formulario from './Formulario.jsx'

// se borra al cerrar la pestaña
const CLAVE = 'boveda-token'

export default function App() {
  const [token, setToken] = useState(() => sessionStorage.getItem(CLAVE) ?? '')
  const [empresas, setEmpresas] = useState(null)
  const [programacionActiva, setProgramacionActiva] = useState(true)
  const [editando, setEditando] = useState(null) // null, 'nueva' o una empresa
  const [viendo, setViendo] = useState(null) // la empresa cuyos documentos se consultan
  const [almacen, setAlmacen] = useState('')
  const [error, setError] = useState('')

  const salir = useCallback(() => {
    sessionStorage.removeItem(CLAVE)
    setToken('')
    setEmpresas(null)
    setEditando(null)
    setViendo(null)
  }, [])

  const cargar = useCallback(async () => {
    try {
      const [estado, lista] = await Promise.all([pedir(token, '/estado'), pedir(token, '/clientes')])
      setProgramacionActiva(estado.programacion_activa)
      setEmpresas(lista)
      setAlmacen(estado.almacen)
      setError('')
    } catch (e) {
      if (e.estado === 401) salir()
      setError(e.message)
    }
  }, [token, salir])

  useEffect(() => {
    if (token) cargar()
  }, [token, cargar])

  function entrar(evento) {
    evento.preventDefault()
    const valor = new FormData(evento.target).get('token').trim()
    sessionStorage.setItem(CLAVE, valor)
    setError('')
    setToken(valor)
  }

  if (!token) {
    return (
      <main>
        <h1>Bóveda Fiscal</h1>
        <form className="tarjeta" onSubmit={entrar}>
          <label>
            Token de administración
            <input name="token" type="password" required autoFocus />
          </label>
          {error && <p className="error">{error}</p>}
          <button>Entrar</button>
        </form>
      </main>
    )
  }

  return (
    <main>
      <header>
        <h1>Bóveda Fiscal</h1>
        <button className="secundario" onClick={salir}>Salir</button>
      </header>

      {almacen && (
        <p className={almacen === 'disco' ? 'modo' : 'modo produccion'}>
          {almacen === 'disco' ? 'Pruebas · archivos en el disco de esta máquina' : `Producción · ${almacen}`}
        </p>
      )}
      {error && <p className="error">{error}</p>}
      {!programacionActiva && (
        <p className="aviso">
          La programación está apagada en el servidor: los horarios se guardan, pero nada corre solo.
        </p>
      )}

      {viendo ? (
        <Documentos token={token} empresa={viendo} alVolver={() => setViendo(null)} />
      ) : editando ? (
        <Formulario
          key={editando.codigo ?? 'nueva'}
          token={token}
          empresa={editando === 'nueva' ? null : editando}
          alCancelar={() => setEditando(null)}
          alGuardar={() => {
            setEditando(null)
            cargar()
          }}
        />
      ) : (
        <>
          <button onClick={() => setEditando('nueva')}>Agregar empresa</button>
          {empresas?.length === 0 && <p>Todavía no hay empresas.</p>}
          {empresas?.map((e) => (
            <section className="tarjeta empresa" key={e.codigo}>
              <div>
                <h2>{e.nombre}</h2>
                <p>{e.codigo} · {e.url}</p>
                <p>
                  {e.programada ? `Automática de ${e.ventana_inicio} a ${e.ventana_fin}` : 'Sincronización automática apagada'}
                </p>
                {!e.tiene_llave && <p className="error">Falta la llave</p>}
              </div>
              <div className="botones">
                <button onClick={() => setViendo(e)}>Documentos</button>
                <button className="secundario" onClick={() => setEditando(e)}>Editar</button>
              </div>
            </section>
          ))}
        </>
      )}
    </main>
  )
}
