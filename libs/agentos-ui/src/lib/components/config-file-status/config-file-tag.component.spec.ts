import { TestBed } from '@angular/core/testing'
import { ConfigFile, ConfigFileKindEnum, ConfigFileStateEnum } from '@whoz-oss/agentos-api-client'
import { ConfigFileTagComponent } from './config-file-tag.component'

describe('ConfigFileTagComponent', () => {
  const entry = (state: ConfigFileStateEnum, modified?: boolean): ConfigFile => ({
    kind: ConfigFileKindEnum.AGENT,
    name: 'coday',
    path: 'agents/coday.yaml',
    configId: 'id',
    state,
    modified,
  })

  function render(inputs: { file?: ConfigFile; showDatabase?: boolean; fileLabel?: string }): string {
    const fixture = TestBed.createComponent(ConfigFileTagComponent)
    Object.entries(inputs).forEach(([name, value]) => fixture.componentRef.setInput(name, value))
    fixture.detectChanges()
    return (fixture.nativeElement as HTMLElement).textContent?.replace(/\s+/g, ' ').trim() ?? ''
  }

  it('names the file a config is read from', () => {
    expect(render({ file: entry(ConfigFileStateEnum.FILE) })).toBe('YAML')
    expect(render({ file: entry(ConfigFileStateEnum.FILE), fileLabel: 'SKILL.md' })).toBe('SKILL.md')
  })

  it('says that AgentOS uses a database copy, and whether it differs from the file it masks', () => {
    expect(render({ file: entry(ConfigFileStateEnum.OVERRIDDEN, true) })).toBe('Database Out of sync')
    expect(render({ file: entry(ConfigFileStateEnum.OVERRIDDEN, false) })).toBe('Database Masks YAML')
    expect(render({ file: entry(ConfigFileStateEnum.OVERRIDDEN, false), fileLabel: 'SKILL.md' })).toBe(
      'Database Masks SKILL.md'
    )
  })

  it('marks an out of sync copy with the warning tag', () => {
    const fixture = TestBed.createComponent(ConfigFileTagComponent)
    fixture.componentRef.setInput('file', entry(ConfigFileStateEnum.OVERRIDDEN, true))
    fixture.detectChanges()

    const tags = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('ds-tag'))
    expect(tags.map((tag) => tag.className)).toEqual(['tag tag--neutral', 'tag tag--warning'])
  })

  it('says Database only for a namespace that has config files', () => {
    expect(render({ showDatabase: true })).toBe('Database')
    expect(render({ showDatabase: false })).toBe('')
  })
})
