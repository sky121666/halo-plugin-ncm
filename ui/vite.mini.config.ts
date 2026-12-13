import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'

// Preserve the standalone appearance script and legacy modules for cached themes.
// Only the versioned index entry needs a bundle. No imports can outlive its fingerprint.
export default defineConfig({
  publicDir: 'build/mini-player-modules',
  build: {
    outDir: 'build/mini-player',
    target: 'es2022',
    lib: {
      entry: fileURLToPath(new URL('./build/mini-player-modules/index.js', import.meta.url)),
      formats: ['es'],
      fileName: () => 'index.js',
    },
  },
})
