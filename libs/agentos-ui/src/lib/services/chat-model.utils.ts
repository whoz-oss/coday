import { AiModel, AiProvider, AiProviderApiTypeEnum, ModelApi } from '@whoz-oss/agentos-api-client'
import { buildModelOptions, ModelOption } from '../components/agent-config-form/model-options'
import { ModelChoice } from '../components/composer-autocomplete/model-command'

/** API types that take no reasoning effort (mirrors the backend `AiApiType.supportsReasoningEffort`). */
export const NO_REASONING_EFFORT_API_TYPES: readonly AiProviderApiTypeEnum[] = [
  AiProviderApiTypeEnum.Anthropic,
  AiProviderApiTypeEnum.Gemini,
]

/** What the user reads for the API a model is called through; a model without one is on "Auto". */
export const MODEL_API_LABELS: Readonly<Record<ModelApi, string>> = {
  [ModelApi.CHAT_COMPLETIONS]: 'Chat completions',
  [ModelApi.RESPONSES]: 'Responses',
  [ModelApi.MESSAGES]: 'Messages',
}

/**
 * Transcription models (the platform `WHISPER` alias, or an API name such as `openai/whisper-1`) are not chat
 * models: an agent cannot run on them, so no place that lets a user pick the model of a case offers them.
 */
const TRANSCRIPTION_MODEL = /whisper/i

/** True when [model] can run an agent: neither its alias nor its API model name is a transcription model. */
export function isChatModel(model: AiModel): boolean {
  return !TRANSCRIPTION_MODEL.test(model.alias ?? '') && !TRANSCRIPTION_MODEL.test(model.apiModelName ?? '')
}

/** The models of [models] an agent can run on. */
export function chatModels(models: AiModel[]): AiModel[] {
  return models.filter(isChatModel)
}

/**
 * The choices of a model picker for a case: the aliases first, then the API model names no alias already
 * answers for (see [buildModelOptions]), transcription models left out. Each [ModelOption.value] is what the
 * case stores in `modelName`.
 */
export function chatModelOptions(models: AiModel[]): ModelOption[] {
  const { aliases, apiNames } = buildModelOptions(chatModels(models), null)
  return [...aliases, ...apiNames]
}

/** The best of [candidates] as the server ranks them: namespace-scoped over platform, then the higher priority. */
function bestModel(candidates: AiModel[]): AiModel | undefined {
  let best: AiModel | undefined
  for (const candidate of candidates) {
    if (!best) {
      best = candidate
      continue
    }
    const scope = (candidate.namespaceId ? 1 : 0) - (best.namespaceId ? 1 : 0)
    if (scope > 0 || (scope === 0 && candidate.priority > best.priority)) best = candidate
  }
  return best
}

/**
 * The model a case-level name resolves to, the way the server does (`AiModelServiceImpl.findAiModel`): an alias first,
 * then an API model name, both case-insensitively; among several, the namespace-scoped one beats the platform one,
 * then the higher priority wins.
 */
export function resolveModel(models: AiModel[], name: string): AiModel | undefined {
  const wanted = name.trim().toLowerCase()
  if (!wanted) return undefined
  return (
    bestModel(models.filter((model) => model.alias?.toLowerCase() === wanted)) ??
    bestModel(models.filter((model) => model.apiModelName.toLowerCase() === wanted))
  )
}

/**
 * The [choices] with `effortSupported` set to false on those whose model resolves to a provider that takes no
 * reasoning effort (Anthropic, Gemini). A model or a provider that is not known leaves the choice as it is (unknown
 * reads as supported), and so does the way back to each agent's own model.
 */
export function withEffortSupport(choices: ModelChoice[], models: AiModel[], providers: AiProvider[]): ModelChoice[] {
  if (providers.length === 0) return choices
  return choices.map((choice) => {
    if (choice.model === null) return choice
    const providerId = resolveModel(models, choice.model)?.aiProviderId
    const apiType = providers.find((provider) => provider.id === providerId)?.apiType
    return apiType !== undefined && NO_REASONING_EFFORT_API_TYPES.includes(apiType)
      ? { ...choice, effortSupported: false }
      : choice
  })
}
