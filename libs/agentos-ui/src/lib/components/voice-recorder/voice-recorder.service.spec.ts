import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting, TestRequest } from '@angular/common/http/testing'
import { TestBed } from '@angular/core/testing'
import { Configuration, ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { VOICE_MEDIA_PORT, VoiceMediaPort } from './voice-media.port'
import { VoiceRecorderHandlers, VoiceRecorderService } from './voice-recorder.service'
import { MAX_RECORDING_MS, VOICE_ERRORS } from './voice-recorder.utils'

/** MediaRecorder / getUserMedia do not exist in jsdom: these doubles stand in for them. */
class FakeRecorder {
  state: 'inactive' | 'recording' = 'inactive'
  ondataavailable: ((event: { data: Blob }) => void) | null = null
  onstop: (() => void) | null = null
  onerror: (() => void) | null = null
  data = new Blob(['audio-bytes'])
  constructor(readonly mimeType: string) {}
  start = jest.fn(() => {
    this.state = 'recording'
  })
  stop = jest.fn(() => {
    this.state = 'inactive'
    this.ondataavailable?.({ data: this.data })
    this.onstop?.()
  })
}

function fakeStream() {
  const track = { stop: jest.fn() }
  return { stream: { getTracks: () => [track] } as unknown as MediaStream, track }
}

const flush = async () => {
  for (let i = 0; i < 20; i++) await Promise.resolve()
}

const VOICE_RESPONSE = { transcript: 'hello', path: 'voice-messages/v.webm' }

/** The form of a request, as the server reads it. */
const formOf = (req: TestRequest) => req.request.body as FormData

describe('VoiceRecorderService', () => {
  let media: { [K in keyof VoiceMediaPort]: jest.Mock }
  let http: HttpTestingController
  let recorder: FakeRecorder
  let mic: ReturnType<typeof fakeStream>
  let service: VoiceRecorderService
  let handlers: Required<Omit<VoiceRecorderHandlers, 'messageSettings'>> & { onSent: jest.Mock }

  const isVoicePost = (req: { method: string; url: string }) =>
    req.method === 'POST' && req.url.endsWith('/voice-messages')
  /** Waits for the post to be made, if it is, and answers it (a success unless told otherwise). */
  const answer = async (respond: (req: TestRequest) => void = (req) => req.flush(VOICE_RESPONSE)) => {
    await flush()
    respond(http.expectOne(isVoicePost))
  }
  const refuse = (status: number) => (req: TestRequest) =>
    status === 0
      ? req.error(new ProgressEvent('error'))
      : req.flush({ message: 'refused' }, { status, statusText: 'Refused' })
  /** Stops the recording and answers its post. */
  const send = async (respond?: (req: TestRequest) => void): Promise<boolean> => {
    const sending = service.stopAndSend()
    await answer(respond)
    return sending
  }

  beforeEach(() => {
    jest.useFakeTimers()
    mic = fakeStream()
    media = {
      isTypeSupported: jest.fn().mockReturnValue(true),
      getUserMedia: jest.fn().mockImplementation(() => Promise.resolve(mic.stream)),
      createRecorder: jest.fn().mockImplementation((_stream: MediaStream, mimeType: string) => {
        recorder = new FakeRecorder(mimeType)
        return recorder as unknown as MediaRecorder
      }),
    }
    handlers = { onSending: jest.fn(), onSent: jest.fn(), onSendFailed: jest.fn() }
    TestBed.configureTestingModule({
      providers: [
        VoiceRecorderService,
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: Configuration, useValue: new Configuration({ basePath: '/agentos-api' }) },
        { provide: VOICE_MEDIA_PORT, useValue: media },
      ],
    })
    service = TestBed.inject(VoiceRecorderService)
    http = TestBed.inject(HttpTestingController)
  })

  afterEach(() => {
    http.verify()
    jest.useRealTimers()
    TestBed.resetTestingModule()
  })

  describe('format selection', () => {
    it('records in the first supported format and names the file after it', async () => {
      media.isTypeSupported.mockImplementation((m: string) => m === 'audio/mp4')
      await service.start('c-1', handlers)
      expect(media.createRecorder).toHaveBeenCalledWith(mic.stream, 'audio/mp4')

      let file!: File
      await send((req) => {
        file = formOf(req).get('audio') as File
        req.flush(VOICE_RESPONSE)
      })

      expect(file.type).toBe('audio/mp4')
      expect(file.name).toBe('voice.m4a')
    })

    it('prefers webm/opus when available', async () => {
      await service.start('c-1', handlers)
      expect(media.createRecorder).toHaveBeenCalledWith(mic.stream, 'audio/webm;codecs=opus')
    })

    it('fails without asking for the microphone when no format is supported', async () => {
      media.isTypeSupported.mockReturnValue(false)
      await service.start('c-1', handlers)
      expect(media.getUserMedia).not.toHaveBeenCalled()
      expect(service.state()).toBe('error')
      expect(service.error()).toBe(VOICE_ERRORS.unsupported)
    })
  })

  describe('recording', () => {
    it('starts recording and counts the elapsed time', async () => {
      await service.start('c-1', handlers)
      expect(service.state()).toBe('recording')
      expect(service.isActive()).toBe(true)
      expect(recorder.start).toHaveBeenCalled()

      jest.advanceTimersByTime(3_000)

      expect(service.elapsedMs()).toBeGreaterThanOrEqual(3_000)
    })

    it('ignores a second start while recording', async () => {
      await service.start('c-1', handlers)
      await service.start('c-1', handlers)
      expect(media.getUserMedia).toHaveBeenCalledTimes(1)
    })

    it('maps a denied permission and leaves nothing running', async () => {
      media.getUserMedia.mockRejectedValue({ name: 'NotAllowedError' })
      await service.start('c-1', handlers)
      expect(service.state()).toBe('error')
      expect(service.error()).toBe(VOICE_ERRORS.denied)
      expect(media.createRecorder).not.toHaveBeenCalled()
    })

    it('maps a missing microphone', async () => {
      media.getUserMedia.mockRejectedValue({ name: 'NotFoundError' })
      await service.start('c-1', handlers)
      expect(service.error()).toBe(VOICE_ERRORS.noMicrophone)
    })

    it('a new start clears the previous error', async () => {
      media.getUserMedia.mockRejectedValueOnce({ name: 'NotAllowedError' })
      await service.start('c-1', handlers)
      expect(service.error()).not.toBeNull()

      await service.start('c-1', handlers)

      expect(service.error()).toBeNull()
      expect(service.state()).toBe('recording')
    })

    it('releases the microphone when the recorder cannot be created', async () => {
      media.createRecorder.mockImplementation(() => {
        throw { name: 'NotSupportedError' }
      })
      await service.start('c-1', handlers)
      expect(mic.track.stop).toHaveBeenCalled()
      expect(service.state()).toBe('error')
    })

    it('a recorder error stops everything and shows an error', async () => {
      await service.start('c-1', handlers)
      recorder.onerror?.()
      expect(mic.track.stop).toHaveBeenCalled()
      expect(service.state()).toBe('error')
      expect(service.error()).toBe(VOICE_ERRORS.interrupted)
    })
  })

  describe('permission prompt race', () => {
    it('releases the microphone granted after a cancel', async () => {
      let grant!: (stream: MediaStream) => void
      media.getUserMedia.mockReturnValue(new Promise<MediaStream>((resolve) => (grant = resolve)))
      const started = service.start('c-1', handlers)
      expect(service.state()).toBe('starting')

      service.cancel()
      grant(mic.stream)
      await started

      expect(mic.track.stop).toHaveBeenCalled()
      expect(media.createRecorder).not.toHaveBeenCalled()
      expect(service.state()).toBe('idle')
    })
  })

  describe('sending', () => {
    it('stops the recorder, posts the audio with its duration as a FORM field and releases the microphone', async () => {
      await service.start('case-9', handlers)
      jest.advanceTimersByTime(4_000)

      let request!: TestRequest
      const sent = await send((req) => {
        request = req
        req.flush(VOICE_RESPONSE)
      })

      expect(sent).toBe(true)
      expect(recorder.stop).toHaveBeenCalled()
      expect(mic.track.stop).toHaveBeenCalled()
      expect(request.request.url).toBe('/agentos-api/api/cases/case-9/voice-messages')
      expect(request.request.params.keys()).toEqual([])
      const form = request.request.body as FormData
      expect(form.get('audio')).toBeInstanceOf(File)
      expect(Number(form.get('durationMs'))).toBeGreaterThanOrEqual(4_000)
      expect(form.has('answerToEventId')).toBe(false)
      expect(service.state()).toBe('idle')
    })

    it('sends the model and the effort chosen in the composer, read when the recording is sent', async () => {
      let chosen: { modelName?: string; reasoningEffort?: ReasoningEffort } = { modelName: 'SMALL' }
      await service.start('c-1', { ...handlers, messageSettings: () => chosen })
      // Chosen while recording: what counts is the choice at the moment of sending.
      chosen = { modelName: 'BIG', reasoningEffort: ReasoningEffort.HIGH }

      let form!: FormData
      await send((req) => {
        form = formOf(req)
        req.flush(VOICE_RESPONSE)
      })

      expect(form.get('modelName')).toBe('BIG')
      expect(form.get('reasoningEffort')).toBe('HIGH')
    })

    it('sends only the fields that were chosen', async () => {
      await service.start('c-1', { ...handlers, messageSettings: () => ({ reasoningEffort: ReasoningEffort.LOW }) })

      let form!: FormData
      await send((req) => {
        form = formOf(req)
        req.flush(VOICE_RESPONSE)
      })

      expect(form.has('modelName')).toBe(false)
      expect(form.get('reasoningEffort')).toBe('LOW')
    })

    it('sends no choice when the host gives none', async () => {
      await service.start('c-1', handlers)

      let form!: FormData
      await send((req) => {
        form = formOf(req)
        req.flush(VOICE_RESPONSE)
      })

      expect(form.has('modelName')).toBe(false)
      expect(form.has('reasoningEffort')).toBe(false)
    })

    it('tells the host before and after the post', async () => {
      await service.start('c-1', handlers)
      await send()
      expect(handlers.onSending).toHaveBeenCalledTimes(1)
      expect(handlers.onSent).toHaveBeenCalledTimes(1)
      expect(handlers.onSendFailed).not.toHaveBeenCalled()
    })

    it('shows the sending state while the post is in flight', async () => {
      await service.start('c-1', handlers)

      const sending = service.stopAndSend()
      await flush()

      expect(service.state()).toBe('sending')
      expect(service.isActive()).toBe(true)
      expect(service.isBusy()).toBe(true)
      await answer()
      await sending
      expect(service.state()).toBe('idle')
    })

    it('does nothing when nothing is being recorded', async () => {
      expect(await service.stopAndSend()).toBe(false)
      http.expectNone(isVoicePost)
    })

    it('an empty recording is an error and posts nothing', async () => {
      await service.start('c-1', handlers)
      recorder.data = new Blob([])

      const sent = await service.stopAndSend()

      expect(sent).toBe(false)
      http.expectNone(isVoicePost)
      expect(service.error()).toBe(VOICE_ERRORS.empty)
      expect(handlers.onSendFailed).toHaveBeenCalled()
      expect(mic.track.stop).toHaveBeenCalled()
    })

    it.each([
      [409, VOICE_ERRORS.unavailable],
      [413, VOICE_ERRORS.tooLarge],
      [422, VOICE_ERRORS.noSpeech],
      [502, VOICE_ERRORS.transcription],
      [0, VOICE_ERRORS.network],
      [500, VOICE_ERRORS.sendFailed],
    ])('maps an HTTP %s to a message and leaves the composer unchanged', async (status, message) => {
      await service.start('c-1', handlers)

      const sent = await send(refuse(status))

      expect(sent).toBe(false)
      expect(service.state()).toBe('error')
      expect(service.error()).toBe(message)
      expect(handlers.onSent).not.toHaveBeenCalled()
      expect(handlers.onSendFailed).toHaveBeenCalledTimes(1)
      expect(mic.track.stop).toHaveBeenCalled()
    })

    it('a case switch while uploading does not touch the new case state', async () => {
      await service.start('c-1', handlers)
      const sending = service.stopAndSend()
      await flush()
      const pending = http.expectOne(isVoicePost)

      service.reset() // reinitialise() on a case switch
      pending.flush(VOICE_RESPONSE)
      await sending

      expect(handlers.onSent).not.toHaveBeenCalled()
      expect(service.state()).toBe('idle')
    })
  })

  describe('target resolved at send time', () => {
    it('does not resolve the target while recording, only once the recording is sent', async () => {
      const resolver = jest.fn().mockResolvedValue('case-new')
      await service.start(resolver, handlers)
      jest.advanceTimersByTime(2_000)
      expect(resolver).not.toHaveBeenCalled()

      let url = ''
      const sent = await send((req) => {
        url = req.request.url
        req.flush(VOICE_RESPONSE)
      })

      expect(sent).toBe(true)
      expect(resolver).toHaveBeenCalledTimes(1)
      expect(url).toBe('/agentos-api/api/cases/case-new/voice-messages')
      expect(handlers.onSent).toHaveBeenCalledTimes(1)
    })

    it('resolves after the microphone is released, and the host sees the sending state first', async () => {
      const order: string[] = []
      handlers.onSending.mockImplementation(() => order.push('sending'))
      mic.track.stop.mockImplementation(() => order.push('mic-released'))
      const resolver = jest.fn().mockImplementation(async () => {
        order.push('resolve')
        return 'case-new'
      })
      await service.start(resolver, handlers)

      await send()

      expect(order).toEqual(['sending', 'mic-released', 'resolve'])
    })

    it('a resolver that fails is an error: nothing is posted, the microphone is released, the host is told', async () => {
      const resolver = jest.fn().mockRejectedValue(new Error('Could not create the case.'))
      await service.start(resolver, handlers)

      const sent = await service.stopAndSend()

      expect(sent).toBe(false)
      http.expectNone(isVoicePost)
      expect(service.state()).toBe('error')
      expect(service.error()).toBe('Could not create the case.')
      expect(mic.track.stop).toHaveBeenCalled()
      expect(handlers.onSendFailed).toHaveBeenCalledTimes(1)
      expect(handlers.onSent).not.toHaveBeenCalled()
    })

    it('falls back to the generic message when the resolver fails without an error message', async () => {
      await service.start(() => Promise.reject({ status: 500 }), handlers)

      await service.stopAndSend()

      expect(service.error()).toBe(VOICE_ERRORS.sendFailed)
      http.expectNone(isVoicePost)
    })

    it('does not resolve the target of a recording that is cancelled', async () => {
      const resolver = jest.fn().mockResolvedValue('case-new')
      await service.start(resolver, handlers)

      service.cancel()

      expect(resolver).not.toHaveBeenCalled()
      http.expectNone(isVoicePost)
      expect(mic.track.stop).toHaveBeenCalled()
    })

    it('does not resolve the target of an empty recording', async () => {
      const resolver = jest.fn().mockResolvedValue('case-new')
      await service.start(resolver, handlers)
      recorder.data = new Blob([])

      await service.stopAndSend()

      expect(resolver).not.toHaveBeenCalled()
      expect(service.error()).toBe(VOICE_ERRORS.empty)
    })

    it('posts nothing when the recorder is reset while the target is being resolved', async () => {
      let resolve!: (caseId: string) => void
      await service.start(() => new Promise<string>((r) => (resolve = r)), handlers)
      const sending = service.stopAndSend()
      await flush()

      service.reset()
      resolve('case-new')
      const sent = await sending

      expect(sent).toBe(false)
      http.expectNone(isVoicePost)
      expect(handlers.onSent).not.toHaveBeenCalled()
      expect(service.state()).toBe('idle')
    })

    it('sends by itself at the length limit through a resolved target too', async () => {
      const resolver = jest.fn().mockResolvedValue('case-new')
      await service.start(resolver, handlers)

      jest.advanceTimersByTime(MAX_RECORDING_MS + 1_000)
      await flush()

      expect(resolver).toHaveBeenCalledTimes(1)
      expect(http.expectOne(isVoicePost).request.url).toBe('/agentos-api/api/cases/case-new/voice-messages')
    })
  })

  describe('cancel and teardown', () => {
    it('cancel discards the recording, releases the microphone and posts nothing', async () => {
      await service.start('c-1', handlers)

      service.cancel()

      expect(mic.track.stop).toHaveBeenCalled()
      expect(recorder.stop).toHaveBeenCalled()
      http.expectNone(isVoicePost)
      expect(service.state()).toBe('idle')
      expect(service.elapsedMs()).toBe(0)
    })

    it('destroying the host releases the microphone', async () => {
      await service.start('c-1', handlers)
      service.ngOnDestroy()
      expect(mic.track.stop).toHaveBeenCalled()
      expect(service.state()).toBe('idle')
    })

    it('stops counting after a cancel', async () => {
      await service.start('c-1', handlers)
      service.cancel()
      jest.advanceTimersByTime(5_000)
      expect(service.elapsedMs()).toBe(0)
    })
  })

  describe('maximum duration', () => {
    it('sends by itself when the length limit is reached', async () => {
      await service.start('c-1', handlers)

      jest.advanceTimersByTime(MAX_RECORDING_MS + 1_000)
      await answer()
      await flush()

      expect(handlers.onSent).toHaveBeenCalledTimes(1)
      expect(mic.track.stop).toHaveBeenCalled()
      expect(service.state()).toBe('idle')
    })

    it('does not send before the limit', async () => {
      await service.start('c-1', handlers)
      jest.advanceTimersByTime(MAX_RECORDING_MS - 5_000)
      await flush()
      http.expectNone(isVoicePost)
      expect(service.state()).toBe('recording')
    })

    it('sends by itself when the recording nears the server size limit', async () => {
      await service.start('c-1', handlers)
      recorder.ondataavailable?.({ data: new Blob([new Uint8Array(25 * 1024 * 1024)]) })

      jest.advanceTimersByTime(500)
      await answer()
    })
  })
})
