import { sourceStatusLabel, sourceStatusTone } from './pills'

describe('sourceStatusLabel', () => {
  it('translates French Jira statuses into English and keeps English ones as they are', () => {
    expect(sourceStatusLabel('À faire')).toBe('To Do')
    expect(sourceStatusLabel('En cours')).toBe('In Progress')
    expect(sourceStatusLabel('Prêt')).toBe('Ready')
    expect(sourceStatusLabel('Terminé')).toBe('Done')
    expect(sourceStatusLabel('In Progress')).toBe('In Progress')
  })
})

describe('sourceStatusTone', () => {
  it('highlights the statuses a human triaged as ready, whatever the case and the spaces', () => {
    for (const status of [
      'Ready',
      'READY FOR DEV',
      ' Ready for Development ',
      'Ready for fix',
      'Ready to dev',
      'Prêt',
      'pret',
    ]) {
      expect(sourceStatusTone(status)).toBe('ok')
    }
  })

  it('marks the statuses of a ticket being worked on or reviewed as informative', () => {
    for (const status of ['In Progress', 'En cours', 'Technical Review', 'In Review', 'Review']) {
      expect(sourceStatusTone(status)).toBe('info')
    }
  })

  it('leaves the finished and the unknown statuses neutral', () => {
    for (const status of ['Done', 'Closed', 'Resolved', 'Terminé', 'Termine', 'To Do', 'Backlog', '']) {
      expect(sourceStatusTone(status)).toBe('')
    }
  })
})
