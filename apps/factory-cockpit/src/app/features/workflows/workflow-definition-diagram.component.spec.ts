import { TestBed } from '@angular/core/testing'
import { WorkflowDefinitionDiagramComponent } from './workflow-definition-diagram.component'

describe('WorkflowDefinitionDiagramComponent', () => {
  it('sizes and renders run cards and preserves selection', () => {
    const fixture = TestBed.createComponent(WorkflowDefinitionDiagramComponent)
    fixture.componentRef.setInput('steps', [
      { id: 'design', name: 'Design' },
      { id: 'build', name: 'Build', dependsOn: ['design'] },
      { id: 'other', name: 'Other', dependsOn: ['build'] },
    ])
    fixture.componentRef.setInput('executions', [
      { executionId: 'e', stepId: 'build', executionNumber: 1, status: 'running' },
    ])
    fixture.componentRef.setInput('correction', {
      cycleId: 'c',
      cycleNumber: 1,
      maxCycles: 2,
      status: 'running',
      triggeringStepId: 'build',
      returnTargetStepId: 'design',
    })
    fixture.componentRef.setInput('selectedId', 'design')
    const selected = jest.fn()
    fixture.componentInstance.selected.subscribe(selected)
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    const layout = fixture.componentInstance.layout()
    const nodes = host.querySelectorAll<HTMLButtonElement>('[data-step-node]')
    expect(nodes).toHaveLength(3)
    nodes.forEach((node) => expect(node.style.minHeight).toBe(`${layout.cardHeight}px`))
    expect(host.querySelector<HTMLElement>('.diagram')?.style.height).toBe(`${layout.height}px`)
    const build = host.querySelector<HTMLButtonElement>('[data-step-node="build"]')!
    const other = host.querySelector<HTMLButtonElement>('[data-step-node="other"]')!
    expect(build.textContent).toContain('execution 1 · cycle 0 · running')
    expect(build.textContent).toContain('correction 1/2 · running')
    expect(other.textContent).not.toContain('execution ')
    expect(other.textContent).not.toContain('correction ')
    expect(host.querySelector('[data-step-node="design"]')?.getAttribute('aria-pressed')).toBe('true')
    expect(build.getAttribute('aria-pressed')).toBe('false')
    expect(other.getAttribute('aria-pressed')).toBe('false')
    build.click()
    expect(selected).toHaveBeenCalledWith('build')
  })
})
