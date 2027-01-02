import type { Request, RequestHandler, Response } from 'express'

/**
 * What the client needs to know about this server before it renders anything, served read-only and without
 * credentials at `GET /api/config/client`. It holds nothing that is secret: the client reads it once at startup.
 */
export interface ClientConfig {
  /** Hosts whose remote images the markdown of the client may show (exact host, or `*.` suffix). */
  trustedImageHosts: readonly string[]
}

export function createClientConfigHandler(config: ClientConfig): RequestHandler {
  return (_req: Request, res: Response): void => {
    res.setHeader('Cache-Control', 'no-store')
    res.json({ trustedImageHosts: [...config.trustedImageHosts] })
  }
}
