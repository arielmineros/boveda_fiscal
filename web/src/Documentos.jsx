import { useEffect, useState } from 'react'
import { descargar, pedir } from './api.js'

const POR_PAGINA = 20
const SIN_FILTROS = { numero_control: '', codigo_generacion: '', desde: '', hasta: '' }
const NOMBRES = {
  dte_json: 'JSON',
  dte_pdf: 'PDF',
  invalidacion_json: 'JSON invalidación',
  invalidacion_pdf: 'PDF invalidación'
}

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
    } catch (e) {
      setError(e.message)
    }
  }

  const irA = (pagina) => setConsulta({ ...consulta, pagina })

  return (
    <>
      <button className="secundario" onClick={alVolver}>← Empresas</button>
      <h2>Documentos de {empresa.nombre}</h2>

      <form className="tarjeta" onSubmit={buscar}>
        <label>
          Número de control
          <input {...campo('numero_control')} placeholder="DTE-01-..." />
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

      {error && <p className="error">{error}</p>}
      {!documentos && !error && <p>Cargando…</p>}
      {documentos?.length === 0 && <p>No hay documentos con esa búsqueda.</p>}
      {documentos?.map((d) => (
        <section className="tarjeta documento" key={d.id}>
          <strong>{d.numero_control ?? d.codigo_generacion}</strong>
          <p>
            {d.fecha_emision} · {d.receptor_nombre} · {d.monto_total} {d.moneda}
            {d.estado === 'INVALIDADO' && <span className="error"> · Invalidado</span>}
          </p>
          <div className="archivos">
            {d.archivos.map((a) => (
              <button className="secundario" key={a.id} onClick={() => bajar(a)}>
                {NOMBRES[a.rol] ?? a.rol}
                {!a.vigente && ` (versión ${a.version})`}
              </button>
            ))}
          </div>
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
    </>
  )
}
