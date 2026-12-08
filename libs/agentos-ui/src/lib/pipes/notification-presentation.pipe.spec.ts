import { NotificationPresentationPipe } from './notification-presentation.pipe'

describe('NotificationPresentationPipe', () => {
  const pipe = new NotificationPresentationPipe()

  it('gives the title and the detail of the shared wording', () => {
    expect(pipe.transform({ kind: 'finished', agentName: 'Archay' })).toEqual({
      title: 'Archay finished',
      detail: null,
    })
    expect(
      pipe.transform({ kind: 'question', agentName: 'Archay', question: 'Proceed?', options: [], sourceEventId: 'q-1' })
    ).toEqual({ title: 'Archay asks', detail: 'Proceed?' })
  })
})
