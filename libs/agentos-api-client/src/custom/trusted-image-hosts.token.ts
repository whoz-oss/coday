import { InjectionToken } from '@angular/core'

/**
 * Hosts whose remote images the markdown of the app may show: exact hosts, or `*.` suffixes. Empty unless the app gives
 * the list the server announced (`GET /api/config/client`, read once before the app starts): safe by default.
 */
export const TRUSTED_IMAGE_HOSTS = new InjectionToken<readonly string[]>('TRUSTED_IMAGE_HOSTS', {
  providedIn: 'root',
  factory: () => [],
})
