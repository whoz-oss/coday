import { EffectiveSettings, ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { effortLabel } from '../composer-autocomplete/effort-command'
import { modelLabel } from '../composer-autocomplete/model-command'

/** One half of the chip text. [inherited] is true when the value comes from the agent, not from the case. */
export interface ChipPart {
  text: string
  inherited: boolean
}

/** What the chip shows. [effort] is null when it does not apply to the model; [title] is null for the usual tooltip. */
export interface ChipView {
  effort: ChipPart | null
  model: ChipPart
  title: string | null
}

/** What the effort reads when the model keeps the provider's own level. */
const AUTO_EFFORT = 'auto'

const TITLE_FOOTER =
  'Shown for the agent that answers the next message; with Default, other agents (delegation, @mention) may use ' +
  'other models. Click to change, or type /model or /effort.'

/**
 * What the chip of the composer shows.
 *
 * Without [effective] (loading, or nothing resolves) it is today's display: the choices of the case, or "agent default"
 * for what is not chosen. With it, a value that is not chosen on the case is replaced by the one the agent will really
 * use, marked inherited so the chip can tell it from a choice.
 *
 * @param model the model chosen on the case (an alias or an API name), null when none
 * @param effort the effort to show as chosen: the level of the slider waiting to be saved, else the one stored
 * @param effective what the server resolved for the agent that answers next
 */
export function chipView(
  model: string | null,
  effort: ReasoningEffort | null,
  effective: EffectiveSettings | null
): ChipView {
  if (!effective?.apiModelName) {
    return {
      effort: { text: effortLabel(effort), inherited: effort === null },
      model: { text: modelLabel(model), inherited: model === null },
      title: null,
    }
  }
  const modelPart: ChipPart = { text: effective.apiModelName, inherited: model === null }
  const effortPart = effective.effortApplies === false ? null : effortOf(effort, effective)
  return {
    effort: effortPart,
    model: modelPart,
    title: titleOf(model, effort, effective, modelPart, effortPart),
  }
}

/** The text the chip shows, which its accessible name must contain. */
export function chipText(view: ChipView): string {
  return [view.effort?.text, view.model.text].filter((part): part is string => !!part).join(' · ')
}

function effortOf(effort: ReasoningEffort | null, effective: EffectiveSettings): ChipPart {
  if (effort !== null) return { text: effortLabel(effort), inherited: false }
  return { text: effective.reasoningEffort ? effortLabel(effective.reasoningEffort) : AUTO_EFFORT, inherited: true }
}

function titleOf(
  model: string | null,
  effort: ReasoningEffort | null,
  effective: EffectiveSettings,
  modelPart: ChipPart,
  effortPart: ChipPart | null
): string {
  const agent = effective.agentName ?? 'the agent'
  const modelSentence = modelPart.inherited
    ? `Default of agent ${agent}: ${effective.modelAlias ? `${effective.modelAlias} → ` : ''}${effective.apiModelName}.`
    : `Chosen for this case: ${model} → ${effective.apiModelName}, used by ${agent}.`
  const effortSentence =
    effortPart === null
      ? 'Reasoning effort not applied to this model.'
      : effort === null
        ? `Effort of the model: ${effortPart.text}.`
        : `Effort chosen for this case: ${effortPart.text}.`
  return [modelSentence, effortSentence, TITLE_FOOTER].join(' ')
}
