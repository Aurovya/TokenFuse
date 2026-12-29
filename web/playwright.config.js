import { defineConfig } from '@playwright/test'

export default defineConfig({
  testMatch: '**/*.spec.js',
  outputDir: '../target/browser-test',
  use: { channel: process.env.CI ? undefined : 'chrome' }
})
