import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { FullWorkflowStep } from '../../core/factory-api.service'
import { CorrectionCycle, StepExecution } from '../../core/models'

const PAD = 24
const CARD_WIDTH = 216
const COLUMN_GAP = 360
const MIN_CARD_HEIGHT = 80
const ROW_GAP = 32
const RETURN_BASE_DEPTH = 32
const RETURN_LANE_GAP = 22
const RETURN_ANCHOR_INSET = 32
const RETURN_ANCHOR_STEP = 28
const LABEL_OFFSET = 12

export interface DiagramRunContext {
  executions?: StepExecution[]
  correction?: CorrectionCycle
}

export function currentExecutionOf(stepId: string, executions: StepExecution[] = []): StepExecution | undefined {
  return executions.filter((execution) => execution.stepId === stepId).at(-1)
}

export function correctionOf(stepId: string, correction?: CorrectionCycle): CorrectionCycle | undefined {
  return correction?.triggeringStepId === stepId || correction?.returnTargetStepId === stepId ? correction : undefined
}

export function stepCardLines(step: FullWorkflowStep, context: DiagramRunContext = {}): string[] {
  const lines = [`${step.responsibility?.kind ?? ''} · ${step.responsibility?.name ?? ''}`]
  if (step.decision) lines.push(`Decision · ${step.decision.mode}`)
  if (step.join) lines.push(`Join · ${step.join}`)
  if (step.status) lines.push(`${step.status} · ${step.activation ?? ''}`)
  const fail = step.outcomeTransitions?.fail
  if (fail?.action === 'return') {
    // On a human gate the return is the reviewer's Reject, not an agent FAIL.
    const trigger = step.responsibility?.kind === 'human' ? 'REJECT' : 'FAIL'
    lines.push(`${trigger} → ${fail.target ?? ''} · ≤${fail.maxCycles ?? 2} cycles`)
  }
  const research = step.outcomeTransitions?.needsResearch
  if (research?.action === 'return') {
    lines.push(`NEEDS_RESEARCH → ${research.target ?? ''} · ≤${research.maxCycles ?? 2} cycles`)
  }
  const execution = currentExecutionOf(step.id, context.executions)
  if (execution) {
    lines.push(`execution ${execution.executionNumber} · cycle ${execution.cycleNumber ?? 0} · ${execution.status}`)
  }
  const correction = correctionOf(step.id, context.correction)
  if (correction) lines.push(`correction ${correction.cycleNumber}/${correction.maxCycles} · ${correction.status}`)
  if (step.routeDecision) lines.push(`Selected: ${step.routeDecision.selectedRoutes.join(', ')}`)
  return lines
}

export function estimateCardHeight(name: string, lines: string[]): number {
  const titleLines = Math.min(2, Math.max(1, Math.ceil(name.length / 22)))
  const body = lines.reduce((sum, line) => sum + 4 + Math.max(1, Math.ceil(line.length / 26)) * 16, 0)
  return Math.max(MIN_CARD_HEIGHT, 2 + 24 + titleLines * 18 + body)
}

/** Deterministic DAG layout; definition order breaks ties, never changes dependency data. */
export function layoutDefinition(
  steps: FullWorkflowStep[],
  context: DiagramRunContext = {}
): {
  nodes: { step: FullWorkflowStep; x: number; y: number }[]
  edges: {
    from: string
    to: string
    path: string
    label: string
    x: number
    y: number
    kind: 'dependency' | 'fail-return' | 'research-return'
  }[]
  width: number
  height: number
  cardHeight: number
} {
  const levels = new Map<string, number>()
  const index = new Map(steps.map((step) => [step.id, step]))
  function level(id: string, visiting = new Set<string>()): number {
    if (levels.has(id)) return levels.get(id) ?? 0
    if (visiting.has(id)) return 0 // Defensive rendering only; backend rejects cyclic definitions.
    visiting.add(id)
    const dependencies = (index.get(id)?.dependsOn ?? []).filter((dep) => index.has(dep))
    const value = dependencies.length ? 1 + Math.max(...dependencies.map((dep) => level(dep, new Set(visiting)))) : 0
    levels.set(id, value)
    return value
  }
  const cardHeight = Math.max(
    MIN_CARD_HEIGHT,
    ...steps.map((step) => estimateCardHeight(step.name ?? '', stepCardLines(step, context)))
  )
  const returnSpecs = steps.flatMap((step) => {
    const specs = [
      {
        kind: 'fail-return' as const,
        outcome: step.outcomeTransitions?.fail,
        label: step.responsibility?.kind === 'human' ? 'REJECT' : 'FAIL',
      },
      { kind: 'research-return' as const, outcome: step.outcomeTransitions?.needsResearch, label: 'NEEDS_RESEARCH' },
    ]
    return specs.flatMap((spec) =>
      spec.outcome?.action === 'return' && spec.outcome.target && index.has(spec.outcome.target)
        ? [{ ...spec, from: step.id, to: spec.outcome.target }]
        : []
    )
  })
  const returnBand =
    returnSpecs.length === 0
      ? 0
      : Math.ceil(0.75 * (RETURN_BASE_DEPTH + (returnSpecs.length - 1) * RETURN_LANE_GAP)) + LABEL_OFFSET + 12
  const rowSpacing = cardHeight + returnBand + ROW_GAP
  const rows = new Map<number, number>()
  const nodes = steps.map((step) => {
    const column = level(step.id)
    const row = rows.get(column) ?? 0
    rows.set(column, row + 1)
    return { step, x: column * COLUMN_GAP + PAD, y: row * rowSpacing + PAD }
  })
  const positioned = new Map(nodes.map((node) => [node.step.id, node]))
  const edges = nodes.flatMap((node) =>
    (node.step.dependsOn ?? []).flatMap((id) => {
      const parent = positioned.get(id)
      if (!parent) return []
      const x1 = parent.x + CARD_WIDTH
      const y1 = parent.y + 40
      const x2 = node.x
      const y2 = node.y + 40
      const route = parent.step.decision?.routes.find((item) => item.target === node.step.id)
      const label = route ? `${route.name} (${parent.step.decision?.mode})` : node.step.join ? 'join' : ''
      return [
        {
          label,
          kind: 'dependency' as const,
          x: (x1 + x2) / 2,
          y: (y1 + y2) / 2 - 8,
          from: id,
          to: node.step.id,
          path: `M ${x1} ${y1} C ${x1 + 22} ${y1}, ${x2 - 22} ${y2}, ${x2} ${y2}`,
        },
      ]
    })
  )
  const leaving = new Map<string, number>()
  const entering = new Map<string, number>()
  const clampAnchor = (x: number, cardX: number) => Math.max(cardX + 12, Math.min(cardX + CARD_WIDTH - 12, x))
  const returnEdges = returnSpecs.map(({ from, to, kind, outcome, label }, lane) => {
    const source = positioned.get(from)!
    const target = positioned.get(to)!
    const k = leaving.get(from) ?? 0
    const j = entering.get(to) ?? 0
    leaving.set(from, k + 1)
    entering.set(to, j + 1)
    const x1 = clampAnchor(source.x + CARD_WIDTH - RETURN_ANCHOR_INSET - k * RETURN_ANCHOR_STEP, source.x)
    const x2 = clampAnchor(target.x + RETURN_ANCHOR_INSET + j * RETURN_ANCHOR_STEP, target.x)
    const y1 = source.y + cardHeight
    const y2 = target.y + cardHeight
    const depth = RETURN_BASE_DEPTH + lane * RETURN_LANE_GAP
    return {
      from,
      to,
      kind,
      label: `${label} → correction (≤${outcome?.maxCycles ?? 2})`,
      x: (x1 + x2) / 2,
      y: Math.max(y1, y2) + Math.round(0.75 * depth) + LABEL_OFFSET,
      path: `M ${x1} ${y1} C ${x1} ${y1 + depth}, ${x2} ${y2 + depth}, ${x2} ${y2}`,
    }
  })
  return {
    nodes,
    edges: [...edges, ...returnEdges],
    width: Math.max(260, ...nodes.map((node) => node.x + CARD_WIDTH + PAD)),
    height: Math.max(180, ...nodes.map((node) => node.y + cardHeight + returnBand + PAD)),
    cardHeight,
  }
}

@Component({
  selector: 'sf-workflow-definition-diagram',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="scroll" role="region" aria-label="Workflow steps and dependencies" tabindex="0">
      <div class="diagram" [style.width.px]="layout().width" [style.height.px]="layout().height">
        <svg [attr.width]="layout().width" [attr.height]="layout().height" aria-hidden="true">
          <defs>
            <marker
              id="definition-arrow"
              viewBox="0 0 10 10"
              refX="9"
              refY="5"
              markerWidth="6"
              markerHeight="6"
              orient="auto-start-reverse"
            >
              <path d="M 0 0 L 10 5 L 0 10 z" />
            </marker>
          </defs>
          @for (edge of layout().edges; track edge.kind + ':' + edge.from + ':' + edge.to) {
            <path
              class="edge"
              [class.edge--fail-return]="edge.kind === 'fail-return'"
              [class.edge--research-return]="edge.kind === 'research-return'"
              [attr.d]="edge.path"
              marker-end="url(#definition-arrow)"
              [attr.data-dependency]="edge.from + ':' + edge.to"
            />
            @if (edge.label) {
              <text [attr.x]="edge.x" [attr.y]="edge.y" text-anchor="middle" font-size="10">{{ edge.label }}</text>
            }
          }
        </svg>
        @for (node of layout().nodes; track node.step.id) {
          <button
            type="button"
            [style.left.px]="node.x"
            [style.top.px]="node.y"
            [style.min-height.px]="layout().cardHeight"
            [attr.data-step-node]="node.step.id"
            [attr.aria-pressed]="selectedId() === node.step.id"
            [disabled]="disabled()"
            (click)="selected.emit(node.step.id)"
          >
            <strong>{{ node.step.name }}</strong>
            @for (line of cardLines(node.step); track $index) {
              <span>{{ line }}</span>
            }
            <span class="sr-only">Depends on: {{ node.step.dependsOn?.join(', ') || 'none' }}</span>
            @for (route of node.step.decision?.routes ?? []; track route.name) {
              <span class="sr-only">Route {{ route.name }} to {{ route.target }}</span>
            }
          </button>
        }
      </div>
    </div>
  `,
  styles: `
    :host {
      display: block;
      min-width: 0;
    }
    .scroll {
      min-width: 0;
      max-width: 100%;
      box-sizing: border-box;
      overflow: auto;
      border: 1px solid var(--sf-outline);
      border-radius: 8px;
    }
    .diagram {
      position: relative;
    }
    svg {
      position: absolute;
      inset: 0;
      pointer-events: none;
      fill: var(--sf-text-secondary, currentColor);
    }
    svg text {
      paint-order: stroke;
      stroke: var(--color-bg);
      stroke-width: 3px;
    }
    .edge {
      fill: none;
      stroke: var(--sf-text-secondary, currentColor);
      stroke-width: 2;
    }
    .edge--fail-return {
      stroke: var(--color-error, #b3261e);
      stroke-dasharray: 5 4;
    }
    .edge--research-return {
      stroke: var(--color-warning, #b26a00);
      stroke-dasharray: 2 4;
    }
    button {
      position: absolute;
      width: 216px;
      padding: 12px;
      border: 1px solid var(--sf-outline);
      border-radius: 8px;
      background: var(--sf-surface-2);
      color: inherit;
      cursor: pointer;
      text-align: left;
    }
    button[aria-pressed='true'] {
      outline: 2px solid var(--sf-primary, #9fa8ff);
    }
    button:focus-visible {
      outline: 3px solid var(--sf-primary, #9fa8ff);
      outline-offset: 3px;
    }
    strong,
    span {
      display: block;
      overflow-wrap: anywhere;
    }
    strong {
      overflow: hidden;
      display: -webkit-box;
      -webkit-line-clamp: 2;
      -webkit-box-orient: vertical;
    }
    span {
      font-size: 12px;
      margin-top: 4px;
    }
    .sr-only {
      position: absolute;
      width: 1px;
      height: 1px;
      overflow: hidden;
      clip-path: inset(50%);
    }
  `,
})
export class WorkflowDefinitionDiagramComponent {
  readonly steps = input<FullWorkflowStep[]>([])
  readonly selectedId = input<string | null>(null)
  readonly executions = input<StepExecution[]>([])
  readonly correction = input<CorrectionCycle | undefined>()
  readonly disabled = input(false)
  readonly selected = output<string>()
  readonly layout = computed(() =>
    layoutDefinition(this.steps(), { executions: this.executions(), correction: this.correction() })
  )
  protected cardLines(step: FullWorkflowStep): string[] {
    return stepCardLines(step, { executions: this.executions(), correction: this.correction() })
  }
}
