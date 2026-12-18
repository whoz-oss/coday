/**
 * The gateway token: a shared secret Express sends in `X-Gateway-Token` with every identity it forwards to AgentOS
 * and Factory. In `auth` mode they read `X-External-User-Id` only from a request carrying it, so a client that reaches
 * them without going through Express cannot pick its identity.
 *
 * Priority: `CODAY_GATEWAY_TOKEN`, then `AGENTOS_SECURITY_GATEWAY_TOKEN` (the variable AgentOS reads, for a deployment
 * that sets it once for both), then the token the managed runtime generated in `<configDir>/runtime/secrets.json`.
 */

import { readGatewayToken } from './secrets'

export function gatewayTokenFor(configDir: string, env: NodeJS.ProcessEnv = process.env): string | undefined {
  return env.CODAY_GATEWAY_TOKEN || env.AGENTOS_SECURITY_GATEWAY_TOKEN || readGatewayToken(configDir)
}
