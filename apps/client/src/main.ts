import { bootstrapApplication } from '@angular/platform-browser'
import { isDevMode } from '@angular/core'
import { TRUSTED_IMAGE_HOSTS } from '@whoz-oss/agentos-api-client'
import { appConfig } from './app/app.config'
import { App } from './app/app'
import { loadClientConfig } from './app/load-client-config'

// The server announces, once, what the client may show (the hosts whose remote images load): read before the first
// render, so that no message is ever rendered under a list it did not have. It cannot block the start (see its timeout).
loadClientConfig()
  .then((config) =>
    bootstrapApplication(App, {
      ...appConfig,
      providers: [...appConfig.providers, { provide: TRUSTED_IMAGE_HOSTS, useValue: config.trustedImageHosts }],
    })
  )
  .catch((err) => console.error(err))

if ('serviceWorker' in navigator && !isDevMode()) {
  window.addEventListener('load', () => {
    navigator.serviceWorker.register('/sw.js').catch((err) => console.error('[SW] Registration failed:', err))
  })
}
