// las rutas de sesión y de empresa van tal cual; el resto es de administración
const url = (ruta) => (/^\/(sesion|empresa)\b/.test(ruta) ? `/api${ruta}` : `/api/admin${ruta}`)

const avisarSiVencio = (token, respuesta) => {
  if (token && respuesta.status === 401) window.dispatchEvent(new Event('sesion-vencida'))
}

/** Baja un archivo con el token: un enlace directo no podría enviarlo. */
export async function descargar(token, ruta, nombre) {
  const respuesta = await fetch(url(ruta), { headers: { Authorization: `Bearer ${token}` } })
  avisarSiVencio(token, respuesta)
  if (!respuesta.ok) {
    const cuerpo = await respuesta.json().catch(() => null)
    throw new Error(cuerpo?.mensaje ?? `No se pudo descargar (HTTP ${respuesta.status})`)
  }
  const enlace = document.createElement('a')
  enlace.href = URL.createObjectURL(await respuesta.blob())
  enlace.download = nombre
  enlace.click()
  setTimeout(() => URL.revokeObjectURL(enlace.href), 1000)
}

export async function pedir(token, ruta, opciones = {}) {
  const respuesta = await fetch(url(ruta), {
    ...opciones,
    headers: { ...(token && { Authorization: `Bearer ${token}` }), 'Content-Type': 'application/json' }
  })
  avisarSiVencio(token, respuesta)
  const texto = await respuesta.text()
  let cuerpo = null
  try {
    cuerpo = texto ? JSON.parse(texto) : null
  } catch {
    // por ejemplo, la página de error de nginx cuando la API está apagada
  }
  if (!respuesta.ok) {
    const error = new Error(cuerpo?.mensaje ?? `La API no responde (HTTP ${respuesta.status})`)
    error.estado = respuesta.status
    throw error
  }
  return cuerpo
}
