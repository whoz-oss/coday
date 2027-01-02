import { loadClientConfig } from './load-client-config'

const answer = (body: unknown, ok = true): typeof fetch =>
  (async () => ({ ok, json: async () => body }) as unknown as Response) as typeof fetch

describe('loadClientConfig', () => {
  it('reads the trusted image hosts the server announces', async () => {
    const fetchImpl = jest.fn(answer({ trustedImageHosts: ['img.example.com', '*.cdn.example.com'] }))
    await expect(loadClientConfig(fetchImpl)).resolves.toEqual({
      trustedImageHosts: ['img.example.com', '*.cdn.example.com'],
    })
    expect(fetchImpl).toHaveBeenCalledWith(
      '/api/config/client',
      expect.objectContaining({ headers: expect.anything() })
    )
  })

  it('drops what is not a string', async () => {
    await expect(loadClientConfig(answer({ trustedImageHosts: ['a.example.com', 1, null, {}] }))).resolves.toEqual({
      trustedImageHosts: ['a.example.com'],
    })
  })

  it.each([
    ['an error status', answer({ trustedImageHosts: ['a.example.com'] }, false)],
    ['no list', answer({})],
    ['a list that is not one', answer({ trustedImageHosts: 'a.example.com' })],
    ['no body', answer(null)],
    [
      'a body that is not JSON',
      (async () => ({ ok: true, json: async () => JSON.parse('<html>') })) as unknown as typeof fetch,
    ],
    ['a request that fails', (async () => Promise.reject(new Error('offline'))) as typeof fetch],
  ])('trusts no host on %s', async (_label, fetchImpl) => {
    await expect(loadClientConfig(fetchImpl)).resolves.toEqual({ trustedImageHosts: [] })
  })
})
