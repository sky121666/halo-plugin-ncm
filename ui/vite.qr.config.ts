import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'

export default defineConfig({
  build: {
    outDir: 'build/qr',
    emptyOutDir: true,
    sourcemap: false,
    lib: {
      entry: fileURLToPath(new URL('./src/qrHelper.ts', import.meta.url)),
      formats: ['es'],
      fileName: () => 'qr.js',
    },
  },
})
