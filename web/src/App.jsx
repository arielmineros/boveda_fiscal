import { useCallback, useEffect, useState } from 'react'
import { pedir } from './api.js'
import AccesoEmpresa from './AccesoEmpresa.jsx'
import Documentos from './Documentos.jsx'
import Formulario from './Formulario.jsx'
import Sincronizar from './Sincronizar.jsx'

// se borra al cerrar la pestaña
const CLAVE = 'boveda-sesion'

export default function App() {
  const [sesion, setSesion] = useState(() => JSON.parse(sessionStorage.getItem(CLAVE) ?? 'null'))
  const token = sesion?.token ?? ''
  const esAdmin = sesion?.rol === 'admin'
  const [entrando, setEntrando] = useState(false)
  const [empresas, setEmpresas] = useState(null)
  const [programacionActiva, setProgramacionActiva] = useState(true)
  const [editando, setEditando] = useState(null) // null, 'nueva' o una empresa
  const [viendo, setViendo] = useState(null) // la empresa cuyos documentos se consultan
  const [sincronizando, setSincronizando] = useState(null) // código de la empresa
  const [almacen, setAlmacen] = useState('')
  const [error, setError] = useState('')

  const salir = useCallback(() => {
    sessionStorage.removeItem(CLAVE)
    setSesion(null)
    setEmpresas(null)
    setEditando(null)
    setViendo(null)
    setSincronizando(null)
  }, [])

  const cargar = useCallback(async () => {
    try {
      const [estado, lista] = await Promise.all([pedir(token, '/estado'), pedir(token, '/clientes')])
      setProgramacionActiva(estado.programacion_activa)
      setEmpresas(lista)
      setAlmacen(estado.almacen)
      setError('')
    } catch (e) {
      setError(e.message)
    }
  }, [token])

  useEffect(() => {
    if (token && esAdmin) cargar()
  }, [token, esAdmin, cargar])

  useEffect(() => {
    const vencida = () => {
      salir()
      setError('La sesión venció. Vuelva a entrar.')
    }
    window.addEventListener('sesion-vencida', vencida)
    return () => window.removeEventListener('sesion-vencida', vencida)
  }, [salir])

  async function entrar(evento) {
    evento.preventDefault()
    const datos = new FormData(evento.target)
    setEntrando(true)
    setError('')
    try {
      const nueva = await pedir('', '/sesion', {
        method: 'POST',
        body: JSON.stringify({ usuario: datos.get('usuario'), clave: datos.get('clave') })
      })
      sessionStorage.setItem(CLAVE, JSON.stringify(nueva))
      setSesion(nueva)
    } catch (e) {
      setError(e.message)
    }
    setEntrando(false)
  }

  function cerrarSesion() {
    // si la API no responde igual se sale; la sesión vence sola
    pedir(token, '/sesion', { method: 'DELETE' }).catch(() => {})
    setError('')
    salir()
  }

  if (!token) {
    return (
      <main className="pagina-autenticacion">
        <section className="presentacion">
          <div className="marca">
            <span className="marca-icono" aria-hidden="true">B</span>
            <span>Bóveda Fiscal</span>
          </div>
          <div className="presentacion-texto">
            <p className="sobrelinea">ADMINISTRACIÓN FISCAL</p>
            <h1>Todo en orden.<br />Todo bajo control.</h1>
            <p>Consulta tus documentos fiscales desde un solo lugar.</p>
          </div>
          <p className="presentacion-pie">Acceso privado</p>
        </section>

        <section className="acceso">
          <div className="acceso-cabecera">
            <p className="sobrelinea">BIENVENIDO</p>
            <h2>Iniciar sesión</h2>
            <p>Ingresa tu usuario y contraseña.</p>
          </div>
          <form className="tarjeta formulario-acceso" onSubmit={entrar}>
            <label>
              Usuario
              <input name="usuario" autoComplete="username" required autoFocus />
            </label>
            <label>
              Contraseña
              <input name="clave" type="password" autoComplete="current-password" required />
            </label>
            {error && <p className="error" role="alert">{error}</p>}
            <button className="boton-principal" disabled={entrando}>Entrar al portal <span aria-hidden="true">→</span></button>
          </form>
          <p className="nota-seguridad"><span aria-hidden="true">●</span> Conexión protegida</p>
        </section>
      </main>
    )
  }

  const empresaSincronizando = empresas?.find((empresa) => empresa.codigo === sincronizando)
  const empresasProgramadas = empresas?.filter((empresa) => empresa.programada).length ?? 0

  return (
    <main className="app-shell">
      <header className="barra-superior">
        <div className="marca">
          <span className="marca-icono" aria-hidden="true">B</span>
          <span className="marca-texto">
            <strong>Bóveda Fiscal</strong>
            <small>{esAdmin ? 'Consola de administración' : 'Consulta de documentos'}</small>
          </span>
        </div>
        <div className="acciones-cuenta">
          <span className="sesion-segura"><span aria-hidden="true">●</span> Sesión segura</span>
          <button className="secundario boton-salir" onClick={cerrarSesion}>Salir</button>
        </div>
      </header>

      {!esAdmin ? (
        <section className="contenido">
          <Documentos token={token} base="/empresa" nombre={sesion.empresa} />
        </section>
      ) : (
      <section className="contenido">
        <div className="barra-entorno">
          {almacen && (
            <p className={almacen === 'disco' ? 'modo' : 'modo produccion'}>
              <span className="punto-estado" aria-hidden="true" />
              {almacen === 'disco' ? 'Pruebas · archivos en disco' : `Producción · ${almacen}`}
            </p>
          )}
          <span className="estado-programacion">
            <span className={`punto-estado ${programacionActiva ? 'activo' : 'pausado'}`} aria-hidden="true" />
            Programación {programacionActiva ? 'activa' : 'apagada'}
          </span>
        </div>
        {error && <p className="error aviso-error" role="alert">{error}</p>}
        {!programacionActiva && (
          <p className="aviso" role="status">
            La programación está apagada en el servidor: los horarios se guardan, pero nada corre solo.
          </p>
        )}

        {empresaSincronizando ? (
          <Sincronizar
            token={token}
            empresa={empresaSincronizando}
            alVolver={() => setSincronizando(null)}
            alTerminar={cargar}
          />
        ) : viendo ? (
          <Documentos
            token={token}
            base={`/clientes/${viendo.codigo}`}
            nombre={viendo.nombre}
            alVolver={() => setViendo(null)}
          />
        ) : editando ? (
          <>
            <Formulario
              key={`datos-${editando.codigo ?? 'nueva'}`}
              token={token}
              empresa={editando === 'nueva' ? null : editando}
              alCancelar={() => setEditando(null)}
              alGuardar={() => {
                setEditando(null)
                cargar()
              }}
            />
            {editando !== 'nueva' && (
              <AccesoEmpresa key={`acceso-${editando.codigo}`} token={token} empresa={editando} alCambiar={cargar} />
            )}
          </>
        ) : (
          <>
            <div className="encabezado-pagina">
              <div>
                <p className="sobrelinea">RESUMEN</p>
                <h1>Empresas conectadas</h1>
                <p className="texto-secundario">Administra conexiones y consulta documentos fiscales.</p>
              </div>
              <button className="boton-principal" onClick={() => setEditando('nueva')}>
                <span className="icono-mas" aria-hidden="true">+</span> Agregar empresa
              </button>
            </div>

            <div className="resumen">
              <section className="tarjeta indicador">
                <span className="indicador-icono" aria-hidden="true">01</span>
                <div><small>Empresas</small><strong>{empresas?.length ?? '—'}</strong></div>
              </section>
              <section className="tarjeta indicador">
                <span className="indicador-icono indicador-verde" aria-hidden="true">↻</span>
                <div><small>Con sincronización automática</small><strong>{empresas ? empresasProgramadas : '—'}</strong></div>
              </section>
              <section className="tarjeta indicador">
                <span className="indicador-icono indicador-ambar" aria-hidden="true">▤</span>
                <div><small>Almacenamiento</small><strong className="indicador-almacen">{almacen || '—'}</strong></div>
              </section>
            </div>

            <div className="lista-empresas">
              <div className="titulo-seccion">
                <h2>Directorio de empresas</h2>
                {empresas && <span>{empresas.length} {empresas.length === 1 ? 'empresa' : 'empresas'}</span>}
              </div>
              {empresas === null && !error && (
                <section className="tarjeta estado-vacio" role="status">Cargando empresas…</section>
              )}
              {empresas?.length === 0 && (
                <section className="tarjeta estado-vacio">
                  <span className="vacio-icono" aria-hidden="true">＋</span>
                  <h3>Aún no hay empresas</h3>
                  <p>Agrega una empresa para empezar a gestionar sus documentos.</p>
                  <button className="secundario" onClick={() => setEditando('nueva')}>Agregar primera empresa</button>
                </section>
              )}
              {empresas?.map((e) => (
                <section className="tarjeta empresa" key={e.codigo}>
                  <span className="empresa-inicial" aria-hidden="true">{e.nombre?.trim().charAt(0).toUpperCase() || 'E'}</span>
                  <div className="empresa-info">
                    <div className="empresa-titulo">
                      <h3>{e.nombre}</h3>
                      <span className={`estado-sync ${e.programada ? 'sync-activa' : 'sync-pausada'}`}>
                        <span className="punto-estado" aria-hidden="true" />
                        {e.programada ? 'Automática' : 'Manual'}
                      </span>
                    </div>
                    <p className="empresa-codigo">{e.codigo}</p>
                    <p className="empresa-url">{e.url}</p>
                    {e.usuario && <p className="empresa-codigo">Usuario de consulta: {e.usuario}</p>}
                    <p className="empresa-horario">
                      {e.programada ? `Horario · ${e.ventana_inicio} – ${e.ventana_fin}` : 'Sincronización automática apagada'}
                    </p>
                    {!e.tiene_llave && <p className="error llave-ausente">Falta la llave de la empresa</p>}
                  </div>
                  <div className="botones acciones-empresa">
                    <button onClick={() => setViendo(e)}>Ver documentos <span aria-hidden="true">→</span></button>
                    <button className="secundario" onClick={() => setSincronizando(e.codigo)}>Sincronizar</button>
                    <button className="secundario" onClick={() => setEditando(e)}>Editar</button>
                  </div>
                </section>
              ))}
            </div>
          </>
        )}
      </section>
      )}
    </main>
  )
}
