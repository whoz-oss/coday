import { HttpClient, HttpErrorResponse } from '@angular/common/http'
import { TestBed } from '@angular/core/testing'
import { Configuration } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import {
  CaseSteeringStateService,
  STEERING_KEY_PREFIX,
  textBeforeDraft,
  withoutSentText,
} from './case-steering-state.service'

describe('textBeforeDraft', () => {
  it('puts the texts in order before the draft, a blank line apart', () => {
    expect(textBeforeDraft(['one', 'two'], 'draft')).toBe('one\n\ntwo\n\ndraft')
  })

  it('gives the texts alone when there is no draft', () => {
    expect(textBeforeDraft(['one', 'two'], '')).toBe('one\n\ntwo')
    expect(textBeforeDraft(['one'], '  \n')).toBe('one')
  })
})

describe('withoutSentText', () => {
  it('keeps what was typed after the sent text', () => {
    expect(withoutSentText('hello and more', 'hello')).toBe('and more')
    expect(withoutSentText('hello\n\nnext line', 'hello')).toBe('next line')
  })

  it('leaves nothing when the draft is the sent text', () => {
    expect(withoutSentText('  hello ', 'hello')).toBe('')
  })

  it('says the draft was edited when it no longer starts with the sent text', () => {
    expect(withoutSentText('hullo', 'hello')).toBeNull()
  })
})

describe('CaseSteeringStateService', () => {
  let http: { post: jest.Mock; delete: jest.Mock }
  let service: CaseSteeringStateService

  beforeEach(() => {
    localStorage.clear()
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    http = { post: jest.fn().mockReturnValue(of({ id: 's-1' })), delete: jest.fn().mockReturnValue(of(null)) }
    TestBed.configureTestingModule({
      providers: [
        CaseSteeringStateService,
        { provide: HttpClient, useValue: http },
        { provide: Configuration, useValue: { basePath: '/base' } },
      ],
    })
    service = TestBed.inject(CaseSteeringStateService)
    service.bind('c-1')
  })

  afterEach(() => {
    jest.restoreAllMocks()
  })

  describe('send', () => {
    it('posts the text to the case and keeps the message, with the id the server gave it', async () => {
      expect(await service.send('c-1', 'hello', null)).toBe('sent')

      expect(http.post).toHaveBeenCalledWith('/base/api/cases/c-1/steering-messages', { content: 'hello' })
      expect(service.messages().map(({ id, text }) => ({ id, text }))).toEqual([{ id: 's-1', text: 'hello' }])
    })

    it.each([409, 403])('is refused on a %s, and keeps nothing', async (status) => {
      http.post.mockReturnValue(throwError(() => new HttpErrorResponse({ status })))

      expect(await service.send('c-1', 'hello', null)).toBe('refused')
      expect(service.messages()).toEqual([])
    })

    it('fails on any other error, and keeps nothing', async () => {
      http.post.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })))

      expect(await service.send('c-1', 'hello', null)).toBe('failed')
      expect(service.messages()).toEqual([])
    })

    it('keeps nothing when the agent took the message before the answer came', async () => {
      const answer = new Subject<{ id: string }>()
      http.post.mockReturnValue(answer)

      const sending = service.send('c-1', 'hello', null)
      service.markTaken('s-1')
      answer.next({ id: 's-1' })
      answer.complete()

      expect(await sending).toBe('sent')
      expect(service.messages()).toEqual([])
    })

    it('does not remember the messages taken while nothing was sending', async () => {
      service.markTaken('s-1')

      await service.send('c-1', 'hello', null)

      expect(service.messages()).toHaveLength(1)
    })

    it('keeps the message for its own case when the chat has moved to another one meanwhile', async () => {
      const answer = new Subject<{ id: string }>()
      http.post.mockReturnValue(answer)

      const sending = service.send('c-1', 'hello', 'e-7')
      service.bind('c-2')
      answer.next({ id: 's-1' })
      answer.complete()
      await sending

      expect(service.messages()).toEqual([])
      service.bind('c-1')
      expect(service.messages().map(({ id, after }) => ({ id, after }))).toEqual([{ id: 's-1', after: 'e-7' }])
    })

    it('keeps the list of each case apart, and across a new chat of the same case (a reload)', async () => {
      http.post.mockReturnValueOnce(of({ id: 's-1' })).mockReturnValueOnce(of({ id: 's-2' }))
      await service.send('c-1', 'one', null)
      service.bind('c-2')
      await service.send('c-2', 'two', null)

      expect(service.messages().map((message) => message.id)).toEqual(['s-2'])
      service.bind('c-1')
      expect(service.messages().map((message) => message.id)).toEqual(['s-1'])

      TestBed.resetTestingModule()
      TestBed.configureTestingModule({
        providers: [
          CaseSteeringStateService,
          { provide: HttpClient, useValue: http },
          { provide: Configuration, useValue: { basePath: '/base' } },
        ],
      })
      const reloaded = TestBed.inject(CaseSteeringStateService)
      reloaded.bind('c-2')
      expect(reloaded.messages().map((message) => message.text)).toEqual(['two'])
    })

    it('ignores what the storage holds that is not a list of messages', () => {
      localStorage.setItem(STEERING_KEY_PREFIX + 'c-3', '{"not":"a list"}')
      service.bind('c-3')
      expect(service.messages()).toEqual([])
      localStorage.setItem(STEERING_KEY_PREFIX + 'c-3', 'garbage')
      service.bind('c-3')
      expect(service.messages()).toEqual([])
    })
  })

  describe('markTaken', () => {
    it('takes the message out of the list, the others staying in their order', async () => {
      http.post.mockReturnValueOnce(of({ id: 's-1' })).mockReturnValueOnce(of({ id: 's-2' }))
      await service.send('c-1', 'one', null)
      await service.send('c-1', 'two', null)

      service.markTaken('s-1')

      expect(service.messages().map((message) => message.id)).toEqual(['s-2'])
    })
  })

  describe('takeBack', () => {
    beforeEach(async () => {
      await service.send('c-1', 'hello', null)
    })

    it('deletes the message and gives its text', async () => {
      expect(await service.takeBack('c-1', 's-1', () => true)).toBe('hello')

      expect(http.delete).toHaveBeenCalledWith('/base/api/cases/c-1/steering-messages/s-1')
      expect(service.messages()).toEqual([])
    })

    it('gives the text back on a 409 when nothing runs: nobody holds the message any more (the server restarted)', async () => {
      http.delete.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409 })))

      expect(await service.takeBack('c-1', 's-1', () => false)).toBe('hello')
      expect(service.messages()).toEqual([])
    })

    it('keeps the message and gives nothing on a 409, without reporting an error', async () => {
      http.delete.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 409 })))

      expect(await service.takeBack('c-1', 's-1', () => true)).toBeNull()

      expect(service.messages()).toHaveLength(1)
      expect(console.error).not.toHaveBeenCalled()
    })

    it('keeps the message and gives nothing on another error', async () => {
      http.delete.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })))

      expect(await service.takeBack('c-1', 's-1', () => true)).toBeNull()

      expect(service.messages()).toHaveLength(1)
      expect(console.error).toHaveBeenCalled()
    })

    it('gives nothing for a message it does not hold', async () => {
      expect(await service.takeBack('c-1', 'unknown', () => true)).toBeNull()
      expect(http.delete).not.toHaveBeenCalled()
    })

    it('gives nothing when the text was given back meanwhile by the end of the run', async () => {
      const answer = new Subject<null>()
      http.delete.mockReturnValue(answer)

      const taking = service.takeBack('c-1', 's-1', () => true)
      expect(service.release(() => true)).toEqual(['hello'])
      answer.next(null)
      answer.complete()

      expect(await taking).toBeNull()
    })
  })

  describe('release', () => {
    beforeEach(async () => {
      http.post
        .mockReturnValueOnce(of({ id: 's-1' }))
        .mockReturnValueOnce(of({ id: 's-2' }))
        .mockReturnValueOnce(of({ id: 's-3' }))
      await service.send('c-1', 'one', null)
      await service.send('c-1', 'two', 'e-5')
      await service.send('c-1', 'three', 'e-9')
    })

    it('gives the texts of the messages whose event was seen, in order, and keeps the others', () => {
      expect(service.release((id) => id === 'e-5')).toEqual(['one', 'two'])

      expect(service.messages().map((message) => message.text)).toEqual(['three'])
      expect(service.release(() => false)).toEqual([])
      expect(service.release(() => true)).toEqual(['three'])
      expect(service.messages()).toEqual([])
    })

    it('forgets what it gave back for good: a new chat finds nothing', () => {
      service.release(() => true)

      service.bind('c-1')

      expect(service.messages()).toEqual([])
      expect(localStorage.getItem(STEERING_KEY_PREFIX + 'c-1')).toBeNull()
    })
  })
})
