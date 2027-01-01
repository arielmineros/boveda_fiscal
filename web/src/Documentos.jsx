import { useEffect, useState } from 'react'
import { descargar, pedir } from './api.js'

const POR_PAGINA = 20
const SIN_FILTROS = { numero_control: '', codigo_generacion: '', desde: '', hasta: '' }
// un invalidado tiene dos juegos de archivos: el documento original y su invalidación
const GRUPOS = [
  { nombre: 'Original', roles: ['dte_json', 'dte_pdf'] },
  { nombre: 'Invalidación', roles: ['invalidacion_json', 'invalidacion_pdf'] }
]

export default function Documentos({ token, empresa, alVolver }) {
  const [filtros, setFiltros] = useState(SIN_FILTROS)
  const [consulta, setConsulta] = useState({ ...SIN_FILTROS, pagina: 1 })
  const [documentos, setDocumentos] = useState(null)
  const [error, setError] = useState('')
  const base = `/clientes/${empresa.codigo}`

  useEffect(() => {
    let vigente = true
    const parametros = new URLSearchParams({ limite: POR_PAGINA })
    for (const [nombre, valor] of Object.entries(consulta)) {
      if (valor) parametros.set(nombre, String(valor).trim())
    }
    setDocumentos(null)
    setError('')
    pedir(token, `${base}/documentos?${parametros}`)
      .then((lista) => vigente && setDocumentos(lista))
      .catch((e) => vigente && setError(e.message))
    // una respuesta atrasada no debe pisar la de una búsqueda más nueva
    return () => {
      vigente = false
    }
  }, [token, base, consulta])

  const campo = (nombre) => ({
    value: filtros[nombre],
    onChange: (e) => setFiltros({ ...filtros, [nombre]: e.target.value })
  })

  function buscar(evento) {
    evento.preventDefault()
    setConsulta({ ...filtros, pagina: 1 })
  }

  async function bajar(archivo) {
    try {
      await descargar(token, `${base}/archivos/${archivo.id}`, archivo.ruta.split('/').pop())
      setError('')
      return true
    } catch (e) {
      setError(e.message)
      return false
    }
  }

  function botones(archivos) {
    return archivos.map((a) => (
      <button className="secundario" key={a.id} onClick={() => bajar(a)}>
        {a.rol.endsWith('pdf') ? 'PDF' : 'JSON'}
        {!a.vigente && ` (versión ${a.version})`}
      </button>
    ))
  }

  function archivosDe(documento) {
    const invalidado =
      documento.estado === 'INVALIDADO' || documento.archivos.some((a) => a.rol.startsWith('invalidacion'))
    if (!invalidado) return <div className="archivos">{botones(documento.archivos)}</div>
    return (
      <>
        {GRUPOS.map(({ nombre, roles }) => {
          const delGrupo = documento.archivos.filter((a) => roles.includes(a.rol))
          return (
            <div className="archivos" key={nombre}>
              <span className="grupo">{nombre}</span>
              {delGrupo.length ? botones(delGrupo) : <small>No está guardado</small>}
            </div>
          )
        })}
        {documento.archivos.length > 1 && (
          <button className="todos" onClick={() => bajarTodos(documento.archivos)}>Descargar todo</button>
        )}
      </>
    )
  }

  // de uno en uno: la API entrega un archivo por petición
  async function bajarTodos(archivos) {
    for (const archivo of archivos) {
      if (!(await bajar(archivo))) return
    }
  }

  const irA = (pagina) => setConsulta({ ...consulta, pagina })

  return (
    <div className="vista-documentos">
      <button className="volver" onClick={alVolver}><span aria-hidden="true">←</span> Empresas</button>
      <div className="encabezado-pagina encabezado-documentos">
        <div>
          <p className="sobrelinea">ARCHIVO FISCAL</p>
          <h1>Documentos</h1>
          <p className="texto-secundario">Consulta y descarga los documentos de <strong>{empresa.nombre}</strong>.</p>
        </div>
      </div>

      <form className="tarjeta filtros-documentos" onSubmit={buscar}>
        <div className="titulo-seccion titulo-filtros">
          <h2>Buscar documentos</h2>
          <span>Filtra por identificador o fecha de emisión</span>
        </div>
        <label>
          Número de control
          <input {...campo('numero_control')} placeholder="733" />
          <small>Basta una parte del número, con o sin guiones.</small>
        </label>
        <label>
          Código de generación
          <input {...campo('codigo_generacion')} />
        </label>
        <div className="horas">
          <label>
            Emitidos desde
            <input {...campo('desde')} type="date" />
          </label>
          <label>
            Hasta
            <input {...campo('hasta')} type="date" />
          </label>
        </div>
        <div className="botones">
          <button>Buscar</button>
        </div>
      </form>

      {error && <p className="error aviso-error" role="alert">{error}</p>}
      {!documentos && !error && <p className="estado-lista" role="status">Cargando documentos…</p>}
      {documentos?.length === 0 && <p className="estado-lista">No hay documentos con esa búsqueda.</p>}
      {documentos?.map((d) => (
        <section className="tarjeta documento" key={d.id}>
          <strong>{d.numero_control ?? d.codigo_generacion}</strong>
          <p>
            {d.fecha_emision} · {d.receptor_nombre} · {d.monto_total} {d.moneda}
            {d.estado === 'INVALIDADO' && <span className="estado-invalidado"> · Invalidado</span>}
          </p>
          {archivosDe(d)}
        </section>
      ))}

      <div className="botones paginas">
        <button className="secundario" disabled={consulta.pagina === 1} onClick={() => irA(consulta.pagina - 1)}>
          Anterior
        </button>
        <span>Página {consulta.pagina}</span>
        <button
          className="secundario"
          disabled={documentos?.length !== POR_PAGINA}
          onClick={() => irA(consulta.pagina + 1)}
        >
          Siguiente
        </button>
      </div>
    </div>
  )
}
