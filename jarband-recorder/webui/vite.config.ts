import { svelte } from '@sveltejs/vite-plugin-svelte';
import { resolve } from 'node:path';
import { defineConfig } from 'vite';

export default defineConfig({
  base: '/airband/',
  plugins: [svelte()],
  build: {
    outDir: '../src/main/resources/airband',
    emptyOutDir: true,
    rollupOptions: {
      input: {
        main: resolve(__dirname, 'index.html'),
        spectrum: resolve(__dirname, 'spectrum.html')
      }
    }
  }
});
