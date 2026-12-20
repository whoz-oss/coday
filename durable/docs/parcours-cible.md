# coday-durable — parcours cible

Note de conception vérifiée dans le code :
- `agentos/agentos-service` (`ScheduledPromptExecutor`, `AgentServiceImpl`, `AgentLoop`, `LoopWorkflowRunnerService`, `AppToolCallController`, `AppProperties`, `application.yml`)
- `agentos/agentos-http-plugin` (`HttpApiTool`, `HttpRequestFactory`, `HttpResponseMapper`)
- `durable/durable-service` (`SweepService`, `AgentOsClient`, `AgentOsAppTools`, `FactoryClient`, `JevJudge`, `JevClient`, `SlackNotifier`, `GithubIssuesAdapter`, `GithubActionsAdapter`, `FactoryRunsAdapter`, `FailureDiagnosisService`, `DurableProperties`)
- `factory/factory-service` (`CapabilityExecutionService`, `CaseGitOperations`, `AgentOsAppTools`, `WorkstreamServiceController`)

Elle part d'un constat : le parcours initial faisait passer un agent LLM (`Durablay` en mode `SIMPLE`) par chaque tir
du scheduler, alors qu'en mode `direct` il ne fait qu'appuyer sur un bouton (`run_log_sweep`). Elle définit le parcours
cible où chaque brique garde un seul rôle.

## 1. Principes

1. **Le LLM seulement là où il faut juger.** Tout ce qui est déjà décidé est du code.
2. **AgentOS est le seul point de sortie vers l'extérieur** (Factory n'a déjà aucun mécanisme de communication sortante
   propre, ses étapes Git passent par `POST /api/apps/tool-calls` d'AgentOS). Identité de l'utilisateur, connexions
   OAuth / Auth Settings, outils, fournisseurs de modèles, planning : tout passe par AgentOS.
3. **Factory est le seul à enchaîner des étapes de correction** (workflow `bug-fix`).
4. **coday-durable fait le travail fixe d'un sweep** : lecture, filtrage, déduplication, classement, planification et
   exécution des actions, avec un juge court et versionné (`jev`).

## 2. Répartition LLM / code par type de flux (état réel du code)

Tous ces flux existent déjà dans `durable/durable-service` :

| Source (`SourceKind`) | Déterministe (code) | Jugement (LLM / `jev`) |
|---|---|---|
| `DATADOG_LOGS` | lecture depuis le curseur, empreinte, règles (statuts, patterns ignorés, min occurrences), classement, déduplication exacte, création ticket Jira, lancement workflow Factory, notifications Slack | juge `jev` : `criticality` (score), `same-incident` (noul), `fixability` (choice `CODE` / `INFRA` / `THIRD_PARTY` / `NOISE`) |
| `JIRA` | lecture du filtre JQL (`statusCategory != Done`), hash de contenu (titre + description ADF), commentaire Jira si incomplet (`NEEDS_INFO`), transitions (`onStart`, `onPullRequest`), lancement workflow Factory | juge `jev` : commande `readiness` (`nature` BUG / NOT_A_BUG + critères `symptom`, `reproduction`, `location`, …) |
| `GITHUB_ISSUES` | lecture via `GITHUB_API` (`searchIssues`, `getIssue`, `listIssueComments`), hash du texte complet (corps + commentaires), mode `ALERT` (Slack) ou `FIX` (lancement workflow Factory avec `ticket = GH-<number>`, jamais d'écriture Jira) | juge `jev` : même commande `readiness` que Jira |
| `GITHUB_ACTIONS` | lecture via `GITHUB_API` (`listWorkflowRuns`, `getWorkflowRun`, `listWorkflowRunJobs`), suivi des runs en cours, détection d'échec par `(runId, attempt)` et de guérison après rerun, mode `ALERT` (Slack uniquement) | aucun (purement déterministe) |
| `FACTORY_RUNS` | surveillance des runs et workflows Factory (échecs et attentes humaines > `waitDelayMinutes`), collecte bornée et nettoyée des preuves, création du ticket Jira technique (avec réconciliation par label) | optionnel (`DIAGNOSE` / `DIAGNOSE_AND_TICKET`) : agent `Architect` interrogé dans un Case AgentOS dédié (JSON structuré avec références aux preuves `E1`, `E2`…) |
| Workflow Factory `bug-fix` | `prepare-branch` (`create-case-branch`), `build`, `tests`, `open-pr` (`open-pull-request` : commit, push, PR brouillon via `GIT__git_*`) | `BugAnalyst`, `BugFixer`, `BugReviewer` |

Dans tous les cas, **créer le ticket, commenter, transitionner, démarrer le workflow et envoyer le message Slack sont
exécutés en code** : le contenu est déjà décidé par le pipeline, et le code garantit l'idempotence qu'un LLM ne garantit
pas.

## 3. Parcours actuel (rappel)

```
ScheduledPrompt (MINUTE, un par watch)
  └─► Case + agent LLM Durablay (SIMPLE) ──► CODAY_DURABLE__run_log_sweep(watchId)
          RECONCILE → GATHER → GATE → DEDUPE → RANK → TRIAGE → PLAN → ACT → NOTIFY
          ├─ Datadog, Jira, GitHub : AgentOS (app tool-calls)    ✔ déjà via AgentOS
          ├─ Slack                 : token de bot propre à durable  ✘
          ├─ jev                   : clé propre à durable           ✘
          └─ Factory               : appel direct à son API         ✘
```

Problèmes relevés :

- Chaque tir lance un run LLM complet (Case, résolution du modèle, contexte, tokens) pour un simple déclenchement. À 15
  minutes d'intervalle : 96 cases LLM par jour et par watch.
- Deux modes d'exécution des actions coexistent dans `SweepService` (`direct` par défaut, et `agent`). Le mode `agent`
  maintient `record_ticket`, `record_workflow`, `skip_action`, `complete_sweep` et l'audit associé uniquement pour
  surveiller un LLM qui ne prend aucune décision.
- Les accès externes n'ont pas un chemin unique (Slack, `jev` et Factory sont appelés en direct par `durable` avec ses
  propres secrets dans `DurableProperties`).
- Le retour de la PR se fait par interrogation de Factory à chaque sweep (phase `RECONCILE`), bien que la route
  `record_pull_request` existe déjà dans `durable`.

## 4. Parcours cible

```
ScheduledPrompt (MINUTE, un par watch, message = payload JSON {watchId})     ← AgentOS
  └─► AgentLoop unique Durablay (executionMode: LOOP, act = null, aucun appel LLM)
        SEARCH : outil CODAY_DURABLE__run_log_sweep(watchId)
          │  RECONCILE → GATHER → GATE → DEDUPE → RANK → TRIAGE → PLAN → ACT (code) → NOTIFY
          ├─ Datadog, Jira, GitHub → AgentOS app tool-calls                        (implémenté)
          ├─ Slack                 → AgentOS app tool-call SLACK__postMessage      (implémenté)
          ├─ jev                   → AgentOS app tool-call JEV__ask / JEV__askChat (implémenté)
          └─ Factory               → AgentOS app tool-call FACTORY_WORKSTREAM__*   (implémenté)
        Résumé du Case : affiche directement le texte retourné par run_log_sweep

Factory (agents et étapes de code)
  ├─ GIT (branche, commit, push, PR) → AgentOS app tool-calls GIT__git_*           (implémenté)
  └─ fin de open-pull-request        → AgentOS app tool-call CODAY_DURABLE__record_pull_request (implémenté)
```

### Évolution légère d'`AgentLoop` dans AgentOS (Option 1 retenue)

L'inspection du code d'AgentOS a montré que détourner `AgentLoop` sans modifier AgentOS ne fonctionne pas :
- `HttpResponseMapper` (`agentos-http-plugin`) renvoie toujours `structuredOutput = null`, alors que
  `LoopWorkflowRunnerService.search()` échoue immédiatement si `structuredOutput == null` ou si la sortie n'est pas au
  format Whoz `SearchResult`.
- `AgentLoop.resolvePayload()` ignore le message du `ScheduledPrompt` et ne lit que `AgentConfig.loopConfig` (contrairement
  à ce qu'annonce la KDoc de `AgentConfig.loopConfig`), ce qui obligerait à créer un agent par watch.
- `LoopWorkflowRunnerService.run()` exige la présence de l'outil `FreeCaseStarterForUser` (intégration `CASE`) même si
  aucune action n'est lancée, et `LoopRunOutcome.Completed.summary()` écrit `"Started 0 case(s)..."` au lieu du bilan
  de l'outil.

**Modification retenue dans AgentOS (`AgentLoop` / `LoopWorkflowRunnerService`) :**

1. **`act` optionnel dans `AgentLoopPayload`** (`val act: AgentLoopAct? = null`) :
   - Quand `act != null` : comportement actuel inchangé (exige `FreeCaseStarterForUser`, exige `structuredOutput` au
     format `SearchResult`, itère et lance les sous-Cases).
   - Quand `act == null` (mode appel d'outil direct sans fan-out) :
     - N'exige **pas** `FreeCaseStarterForUser` (pas besoin de lier l'intégration `CASE`).
     - Appelle l'outil `search.tool` avec `search.params` et n'exige **pas** `structuredOutput` ni le format `SearchResult`.
     - Retourne un `LoopRunOutcome.ToolExecuted(toolName, output)` dont le `summary()` est directement `result.output`
       (le résumé humain du sweep : événements lus, incidents critiques, tickets créés, workflows démarrés).
2. **Fusion / override depuis le message déclencheur** (conformément à la KDoc existante de `AgentConfig.loopConfig`) :
   - Si le message utilisateur déclencheur contient un JSON valide (soit un `AgentLoopPayload` complet, soit un objet
     fusionné dans `search.params` du `loopConfig` par défaut de l'agent), `AgentLoop` l'utilise.
   - Ainsi, **un seul agent `Durablay` (`executionMode: LOOP`) suffit pour toutes les watches** : son `loopConfig`
     déclare `"search": { "tool": "CODAY_DURABLE__run_log_sweep" }`, et le `ScheduledPrompt` de chaque watch envoie
     simplement `{"search": {"tool": "CODAY_DURABLE__run_log_sweep", "params": {"watchId": "<id>"}}}`.

## 5. Ce qui change, brique par brique

### AgentOS

1. **`AgentLoop` & `LoopWorkflowRunnerService`** :
   - Rendre `act` nullable dans `AgentLoopPayload`.
   - Ajouter la branche `act == null` dans `LoopWorkflowRunnerService` (exécution directe de `search.tool` sans garde
     `FreeCaseStarterForUser` et sans parsing `SearchResult`, retour de `result.output` dans le résumé du Case).
   - Lire le payload dans le premier `MessageEvent` utilisateur s'il contient un `AgentLoopPayload` JSON valide, avec
     repli sur `AgentConfig.loopConfig`.
   - Dans `AgentServiceImpl.resolveAgentDefinition`, ne pas échouer sur l'absence d'`AiModel` / `AiProvider` lorsque
     `agentConfig.resolvedExecutionMode == ExecutionMode.LOOP` (un `AgentLoop` n'utilise aucun modèle).
2. **Intégration `SLACK`** :
   - Intégration `HTTP_API` sur `https://slack.com/api` (`chat.postMessage`) avec un Auth Setting `BEARER_TOKEN`
     (`SLACK_BOT_TOKEN`), et octroi de `SLACK__postMessage` à l'enregistrement `coday-durable`.
3. **Intégration `JEV`** :
   - Intégration `HTTP_API` avec `responseFormat: "json"` (pour préserver l'enveloppe JSON `{model, answers, usage}`
     nécessaire à `JevClient.validate()` et au `JudgeLedger` de `durable`), liée à un Auth Setting `BEARER_TOKEN`
     (`JEV_API_KEY`), et octroyée à `coday-durable`.
   - Par défaut via Requesty (`baseUrl: https://router.requesty.ai`, opération `askChat`, clé Requesty dans `JEV_API_KEY`) :
     voir `agentos-config/integrations/JEV.yaml`. Un modèle déclaré dans AgentOS ne suffit pas : durable passe par des appels
     d'outils d'app, pas par les modèles des agents.
4. **Droits `agentos.apps.registrations` (`application.yml`)** :
   - Dans `coday-durable` : ajouter `FACTORY_WORKSTREAM__*`, `FACTORY_AUTHORING__list_definitions` (utilisé par
     `FactoryClient` pour résoudre le hash d'une définition pinnée `type@version` ou désambiguïser un 409
     `WORKFLOW_DEFINITION_AMBIGUOUS`), `SLACK__*`, et `JEV__*`.
   - Dans `factory` : ajouter `CODAY_DURABLE__record_pull_request`.
5. **Agent `Durablay.yaml`** :
   - Passer en `executionMode: LOOP`, avec uniquement l'intégration `CODAY_DURABLE: [run_log_sweep]` et les opt-outs
     `CASE_FILE_EXCHANGE: []`, `NAMESPACE_FILE_EXCHANGE: []`, `QUERY_USER: []`.

### coday-durable

1. **Suppression du mode `agent`** :
   - Retirer `DurableProperties.Actions`, `ActionExecutor.AGENT`, `ActionBrief`, et les routes/outils `record_ticket`,
     `record_workflow`, `skip_action`, `complete_sweep` du contrat `durable-agent-http-api.yaml` et de `CODAY_DURABLE.yaml`
     (ne restent dans `CODAY_DURABLE` que `run_log_sweep` et `record_pull_request`).
   - Simplifier `SweepService` : le sweep exécute toujours la phase `ACT` en code et se clôture lui-même (`COMPLETED` ou
     `STALLED`).
2. **Prompt du `ScheduledPrompt` (`AgentOsClient.sweepPrompt`)** :
   - Envoyer le payload JSON attendu par `AgentLoop` contenant le `watchId` de la watch (aucun agent à créer ou supprimer
     par watch dans `WatchService`).
3. **Clients externes via `AppTools` (`POST /api/apps/tool-calls`)** :
   - `SlackNotifier` : appeler l'outil Slack d'AgentOS au lieu de `https://slack.com/api` en direct ; retirer
     `durable.slack.botToken`.
   - `JevClient` : appeler l'outil `JEV` d'AgentOS (qui retourne le JSON contenant `answers` et `usage`) ; retirer
     `durable.judge.apiKey` tout en conservant `JudgeLedger` et le calcul de `SweepCost` dans `durable`.
   - `FactoryClient` : passer `start_workflow` (l'en-tête `Idempotency-Key` est déjà supporté et transmis par
     `HttpRequestFactory.buildHeaders` dans `agentos-http-plugin`) et `get_workflow` par `AppTools` sur
     `FACTORY_WORKSTREAM__*` ; retirer `durable.factory.bearerToken`.
4. **Invariants conservés** :
   - Un sweep par créneau `(watchId, slot)`, les checkpoints par phase, l'idempotence (label Jira par occurrence,
     `Idempotency-Key` Factory), les plafonds par sweep et par jour, « jamais de merge ».

### Factory

- Dans `CapabilityExecutionService.resolveCaseGit` (`factory-service`), juste après un `operations.openPullRequest(...)`
  réussi (`run.passed && run.pullRequestUrl != null`) et lorsque `ticket != null` :
  - Appeler en *best-effort* (sans faire échouer l'étape Git si `durable` est absent ou renvoie 404 pour un ticket non
    suivi par `durable`) :
    `tools.call(namespaceId, null, "CODAY_DURABLE__record_pull_request", mapOf("ticket" to ticket, "url" to run.pullRequestUrl, "number" to run.pullRequestNumber, "summary" to ...))`
  - `CaseGitOperations` utilise déjà `io.whozoss.factory.casegit.AppTools` (`POST /api/apps/tool-calls` avec la clé de
    l'app `factory`).
- La phase `RECONCILE` de `coday-durable` (`get_workflow`) reste en place comme **filet de sécurité** si l'appel
  échoue ou si `durable` redémarre au moment de l'ouverture de la PR.

## 6. Ordre de migration

1. **AgentLoop sans `act` dans AgentOS + suppression du mode `agent` dans `coday-durable`.**
   Un seul agent `Durablay` en mode `LOOP`, fin des appels LLM à chaque tick, résumé du sweep directement visible dans
   le Case, nettoyage des outils `record_ticket` / `record_workflow` / `skip_action` / `complete_sweep`.
2. **Notification push de la PR par Factory (`CODAY_DURABLE__record_pull_request`)** et appels `FACTORY_WORKSTREAM__*`
   via AgentOS.
3. **Slack et `jev` via AgentOS (`HTTP_API` + `app tool-calls`)** et retrait des secrets correspondants de
   `DurableProperties`.

Chaque étape est livrable seule, testable indépendamment, et laisse le système fonctionnel.
