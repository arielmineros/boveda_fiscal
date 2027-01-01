import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  // con "npm run dev", las llamadas van a la API local
  server: { proxy: { '/api': 'http://127.0.0.1:8080' } }
})
