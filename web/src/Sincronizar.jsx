import { useEffect, useState } from 'react'
import { pedir } from './api.js'

const ESTADOS = {
  EN_CURSO: 'En curso',
  TERMINADA: 'Terminada',
  PAUSADA: 'Pausada',
  DETENIDA: 'Detenida',
  FALLIDA: 'Falló',
  INTERRUMPIDA: 'Interrumpida'
}
const MOTIVOS = { limite_de_archivos: 'llegó a la cantidad pedida', fin_de_ventana: 'terminó el horario' }

export default function Sincronizar({ token, empresa, alVolver, alTerminar }) {
  const [cantidad, setCantidad] = useState('200')
  const [corrida, setCorrida] = useState(null) // la última de esta empresa
  const [enviando, setEnviando] = useState(false)
  const [error, setError] = useState('')
  const base = `/clientes/${empresa.codigo}`
  // mientras falte historial se trae de lo más antiguo hacia adelante; después solo queda lo nuevo
  const historialCompleto = empresa.checkpoint?.fase === 'incremental'
  const enCurso = corrida?.estado === 'EN_CURSO'

  useEffect(() => {
    pedir(token, `${base}/sincronizaciones?limite=1`)
      .then((lista) => setCorrida(lista[0] ?? null))
      .catch((e) => setError(e.message))
  }, [token, base])

  // se repite tras cada respuesta, también tras un error, hasta que la corrida deje de estar en curso
  useEffect(() => {
    if (!enCurso) return
    let vigente = true
    let espera
    async function consultar() {
      try {
        const actual = await pedir(token, `/sincronizaciones/${corrida.id}`)
        if (!vigente) return
        setError('')
        setCorrida(actual)
        if (actual.estado !== 'EN_CURSO') return alTerminar()
      } catch (e) {
        if (!vigente) return
        setError(e.message)
      }
      espera = setTimeout(consultar, 2000)
    }
    espera = setTimeout(consultar, 2000)
    return () => {
      vigente = false
      clearTimeout(espera)
    }
  }, [token, enCurso, corrida?.id, alTerminar])

  async function lanzar(evento) {
    evento.preventDefault()
    setEnviando(true)
    setError('')
    try {
      setCorrida(
        await pedir(token, `${base}/sincronizaciones`, {
          method: 'POST',
          body: JSON.stringify({
            modo: historialCompleto ? 'incremental' : 'inicial',
            max_archivos: Number(cantidad)
          })
        })
      )
    } catch (e) {
      setError(e.message)
    }
    setEnviando(false)
  }

  async function pausar() {
    try {
      await pedir(token, `/sincronizaciones/${corrida.id}/pausar`, { method: 'POST' })
    } catch (e) {
      setError(e.message)
    }
  }

  return (
    <div className="vista-documentos">
      <button className="volver" onClick={alVolver}><span aria-hidden="true">←</span> Empresas</button>
      <div className="encabezado-pagina encabezado-documentos">
        <div>
          <p className="sobrelinea">SINCRONIZACIÓN MANUAL</p>
          <h1>Sincronizar ahora</h1>
          <p className="texto-secundario">Trae archivos de <strong>{empresa.nombre}</strong> sin esperar al horario.</p>
        </div>
      </div>

      <form className="tarjeta" onSubmit={lanzar}>
        <label>
          Cantidad de archivos
          <input type="number" min="1" step="1" required value={cantidad} onChange={(e) => setCantidad(e.target.value)} />
          <small>
            {historialCompleto
              ? 'El historial ya está completo: se traen los documentos nuevos o cambiados.'
              : 'Empieza por los documentos más antiguos que faltan. Cada documento suele tener dos archivos.'}
            {' '}La sincronización automática no vuelve a descargar lo que ya se trajo.
          </small>
        </label>
        <div className="botones">
          <button className="boton-principal" disabled={enviando || enCurso}>Traer archivos</button>
          {enCurso && <button type="button" className="secundario" onClick={pausar}>Pausar</button>}
        </div>
      </form>

      {error && <p className="error aviso-error" role="alert">{error}</p>}
      {corrida && (
        <section className="tarjeta documento" role="status">
          <strong>
            {enCurso ? 'Sincronización en curso' : 'Última sincronización'}: {ESTADOS[corrida.estado] ?? corrida.estado}
            {MOTIVOS[corrida.motivo] && `, ${MOTIVOS[corrida.motivo]}`}
          </strong>
          <p>{corrida.contadores.archivos_descargados ?? 0} archivos descargados</p>
          {corrida.error && <p className="error">{corrida.error}</p>}
        </section>
      )}
    </div>
  )
}
