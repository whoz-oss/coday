# coday-durable — parcours cible

Note de conception, **brouillon à relire**. Rien n'est implémenté. Elle part d'un constat : le parcours actuel
fait passer un agent LLM (Durablay) par chaque tir du scheduler, alors qu'il ne fait qu'appuyer sur un bouton.
Elle propose un parcours où chaque brique garde un seul rôle.

État vérifié dans le code le jour de la rédaction : `agentos/agentos-service` (`ScheduledPromptExecutor`,
`AgentLoop`, `LoopWorkflowRunnerService`, `AppToolCallController`, `AppProperties`) et `durable/durable-service`
(`SweepService`, `AgentOsClient`, `DurableProperties`).

## 1. Principes

1. **Le LLM seulement là où il faut juger.** Tout ce qui est déjà décidé est du code.
2. **AgentOS est le seul point de sortie vers l'extérieur** (confirmé : Factory n'a aucun mécanisme de
   communication sortante, il n'y a qu'AgentOS). Identité de l'utilisateur, connexions OAuth, outils, fournisseurs
   de modèles, planning : tout passe par AgentOS.
3. **Factory est le seul à enchaîner des étapes** (workflow `bug-fix`).
4. **coday-durable fait le travail fixe d'un sweep** : lecture, filtrage, déduplication, classement, planification,
   avec un juge court et versionné.

## 2. Répartition LLM / code par type de flux

| Flux | Déterministe (code) | Jugement (LLM) |
|---|---|---|
| Dashboard Datadog | lecture depuis le curseur, empreinte, règles (statuts, patterns ignorés, minimum d'occurrences), classement, déduplication exacte | juge jev : criticité, « même incident que X ? », réparable en code ? |
| Ticket Jira | création du ticket depuis le brief du pipeline | `BugAnalyst` : cause racine et plus petite correction |
| Correction | branche, build, tests, commit, push, PR brouillon (étapes de code Factory) | `BugFixer`, `BugReviewer` |
| Issues GitHub | filtrage par labels, doublons, état | tri des cas douteux **(à définir)** |
| CI GitHub | échec reconnaissable (test cassé, erreur connue) | cause racine quand le log est confus **(à définir)** |

Dans tous les cas, **créer le ticket, démarrer le workflow et envoyer le message restent du code** : le contenu
est déjà décidé par le pipeline, et le code garantit l'idempotence qu'un LLM ne garantit pas.

Les lignes « issues GitHub » et « CI GitHub » sont une direction, pas une spécification : aucun code ne les
implémente aujourd'hui.

## 3. Parcours actuel (rappel)

```
ScheduledPrompt (MINUTE, un par watch)
  └─► Case + agent LLM Durablay ──► run_log_sweep(watchId)
          RECONCILE → GATHER → GATE → DEDUPE → RANK → TRIAGE → PLAN → ACT → NOTIFY
          ├─ Datadog, Jira   : AgentOS (tool-calls)         ✔ déjà via AgentOS
          ├─ Slack           : token de bot propre à durable  ✘
          ├─ jev             : clé propre à durable            ✘
          └─ Factory         : appel direct à son API          ✘
```

Problèmes relevés :

- Chaque tir lance un run LLM complet (Case, contexte, tokens) pour un simple déclenchement. À 15 minutes
  d'intervalle : 96 cases par jour et par watch.
- Deux modes d'exécution des actions (`direct` et `agent`). Le mode `agent` ajoute `record_ticket`,
  `record_workflow`, `skip_action`, `complete_sweep`, l'audit et l'état STALLED, pour surveiller un LLM qui ne
  prend aucune décision.
- Les accès externes n'ont pas un chemin unique (Slack et jev hors AgentOS).
- Le retour de la PR se fait par interrogation de Factory à chaque sweep (phase RECONCILE).

## 4. Parcours cible

```
ScheduledPrompt (MINUTE, un par watch)                                  ← AgentOS
  └─► agent LOOP de la watch (aucun appel LLM)
        SEARCH : outil CODAY_DURABLE__run_log_sweep, search.params = {watchId}
          │  RECONCILE → GATHER → GATE → DEDUPE → RANK → TRIAGE → PLAN → ACT (code) → NOTIFY
          ├─ Datadog, Jira      → AgentOS tool-calls               (déjà le cas)
          ├─ Slack              → AgentOS (intégration Slack)       (à faire)
          ├─ jev                → AgentOS (modèle déclaré)          (à faire)
          └─ start_workflow     → AgentOS tool-call FACTORY_WORKSTREAM__*   (à faire)
        ACT de la boucle : liste vide, les actions sont déjà faites par le code du sweep

Factory (agents et étapes de code)
  ├─ GIT (branche, commit, push, PR) → AgentOS tool-calls           (déjà le cas)
  └─ fin de open-pr → AgentOS tool-call CODAY_DURABLE__record_pull_request   (à faire)
```

### Ce que fait un agent LOOP (lu dans le code)

`AgentLoop` est un agent `executionMode: LOOP`, sans LLM. `LoopWorkflowRunnerService` enchaîne :

1. **SEARCH** : appelle l'outil nommé dans `loopConfig.search.tool` avec `search.params` tels quels, lit la sortie
   structurée comme un `SearchResult`, première page seulement.
2. **ACT** : pour chaque élément (50 au plus, `agentos.limits.agent-loop-max-items`), démarre un Case avec
   l'agent `loopConfig.act.agentName` via l'outil `FreeCaseStarterForUser`, au nom de l'utilisateur cible.

Dans ce parcours, le sweep fait lui-même ses actions (ACT de durable, en code) et renvoie une liste vide : la
boucle ne sert que de **déclencheur sans LLM**. Ce détournement est volontaire, il évite de créer un nouveau
mécanisme dans AgentOS.

### Pourquoi pas un agent LLM par incident dans l'ACT de la boucle

C'était l'option A. Elle donnerait un Case lisible par incident, mais le ticket et le workflow sont déjà décidés
par le pipeline : un LLM n'y ajouterait que des tokens et un risque d'oubli. Option retenue : B (ACT en code).

## 5. Ce qui change, brique par brique

### AgentOS

- **Intégration Slack** (HTTP_API sur `chat.postMessage` ou serveur MCP Slack), et son outil ajouté à
  l'enregistrement `coday-durable`.
- **jev déclaré comme fournisseur de modèle** (confirmé possible). Reste à décider comment durable l'appelle, voir
  les points ouverts.
- **Droits** : `FACTORY_WORKSTREAM__*` dans l'enregistrement `coday-durable` ; `CODAY_DURABLE__record_pull_request`
  dans l'enregistrement `factory` (`agentos.apps.registrations`).
- **Un agent LOOP par watch**, avec l'intégration `CASE` liée (l'outil `FreeCaseStarterForUser` doit être présent,
  la boucle l'exige avant de chercher).
- Aucun développement dans le code d'AgentOS pour ce parcours.

### coday-durable

- Supprimer le mode `agent` : l'agent Durablay, les outils `record_ticket`, `record_workflow`, `skip_action`,
  `complete_sweep`, la partie de l'audit qui dépend de l'agent, `ActionExecutor.AGENT`, `ActionBrief`.
- Faire répondre `run_log_sweep` au format `SearchResult` (liste vide, voir points ouverts).
- Créer l'agent LOOP de la watch dans `WatchService.start()` (aujourd'hui seul le ScheduledPrompt est créé), et le
  supprimer dans `stop()` / `delete()`.
- Passer Slack, jev et l'appel à Factory par AgentOS ; retirer les secrets correspondants de `DurableProperties`.
- Conserver : un sweep par créneau `(watchId, slot)`, les checkpoints, l'idempotence (label de ticket,
  `Idempotency-Key`), les plafonds, « jamais de merge ».

### Factory

- À la fin de l'étape `open-pr`, appeler `CODAY_DURABLE__record_pull_request` par app tool-call. Factory ne peut
  joindre durable que par AgentOS.
- RECONCILE de durable (lecture de `get_workflow`) reste un **repli** si l'appel échoue.
- Je n'ai pas trouvé le code de démarrage des workflows de Factory dans le dépôt : à vérifier avant de chiffrer.

## 6. Ordre de migration

1. **Slack et jev via AgentOS.** Le flux ne change pas, on retire des secrets de durable. Étape la plus sûre.
2. **Agent LOOP à la place de Durablay** : suppression du mode `agent` et des outils associés.
3. **`start_workflow` via AgentOS**, puis **push de la PR par Factory**.

Chaque étape est livrable seule et laisse le système fonctionnel.

## 7. Points ouverts

À trancher ou à vérifier avant d'implémenter :

1. **Sortie structurée d'un outil HTTP_API.** `LoopWorkflowRunnerService` exige un `structuredOutput` conforme à
   `SearchResult` (`{data:[{entityType, entityId, targets:[{entityType:"User", entityId}]}], metadata}`), et
   échoue sans. Je n'ai pas vérifié qu'une intégration HTTP_API en produit un (l'intégration `CODAY_DURABLE` est
   configurée en `responseFormat: yaml`). Le code marque lui-même ce format comme « temporaire, lié à un
   fournisseur externe ».
2. **`watchId` dans le `loopConfig`.** `AgentLoop` lit son `loopConfig`, porté par l'agent, et pas le message du
   ScheduledPrompt (la doc de `AgentConfig` laisse entendre le contraire, le code ne le fait pas). D'où un agent
   LOOP par watch. Un agent LOOP unique demanderait un changement dans AgentOS.
3. **Résumé de la boucle.** Avec une liste vide, le résumé du Case indique « 0 retourné » : le résumé utile du
   sweep (événements, critiques, tickets) n'apparaît pas dans le Case. À voir si c'est acceptable.
4. **Appel de jev depuis durable.** Deux voies : un endpoint d'appel de modèle pour les apps (`/api/apps/…`, qui
   n'existe pas aujourd'hui, avec suivi des coûts dans AgentOS), ou envelopper jev dans une intégration HTTP_API
   appelée par `tool-calls`, sans nouveau code mais sans suivi des tokens.
5. **Un Case par tick** reste créé par `ScheduledPromptExecutor` (zéro token, mais bruit dans l'historique). Une
   réutilisation du Case par jour a été envisagée puis écartée pour l'instant.
6. **Issues GitHub et CI GitHub** : périmètre et règles à définir.
7. **Idempotence de `start_workflow` via tool-call** : à confirmer que l'`Idempotency-Key` traverse AgentOS.
