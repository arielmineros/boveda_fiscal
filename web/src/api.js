export async function pedir(token, ruta, opciones = {}) {
  const respuesta = await fetch(`/api/admin${ruta}`, {
    ...opciones,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
  })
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
