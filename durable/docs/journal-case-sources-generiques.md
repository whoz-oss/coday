# Journal du case : coday-durable, superviseur générique multi-sources

> Branche : `feat/coday-durable` (dépôt local `my_coday`). Rien n'est commité ni poussé.
> Rappel du dépôt : ne jamais pousser sur `origin` (whoz-oss/coday), seulement sur `backup` (Benji147/my_coday).
> Agents : Archay (architecture, conception), Sway (implémentation, en sous-cases), Nxay (tentative de build, sans shell).

## 1. Point de départ

### 1.1 La demande

coday-durable ne suivait qu'un flow Datadog : surveiller les logs d'erreur d'un dashboard, créer un ticket
Jira et lancer un workflow Factory `bug-fix`. Benjamin voulait l'ouvrir à tous les flows possibles :

- surveiller les flows Factory et agir en cas de problème (relancer, notifier sur Slack) ;
- traiter une liste de tests TestRail (migration vers Playwright) ;
- traiter une liste de tickets de bug Jira, à partir d'un dashboard de squad filtré sur « moi » ;
- plus tard, Kibana.

### 1.2 Accès au code (début du case)

Les premiers échanges ont buté sur l'accès au bon répertoire :

- les outils du case pointaient d'abord sur un autre clone de coday, sur la branche
  `work/forge/add-git-and-jira-agentos-integration-to-factory`, sans dossier `durable/` ;
- `feat/coday-durable` n'existe pas sur GitHub (branche locale), donc la recherche distante ne pouvait pas aboutir ;
- Benjamin a demandé de travailler en local uniquement, puis a reconfiguré le namespace. Une fois
  l'accès corrigé, le case voyait `feat/coday-durable` (commit `c0c08097`) avec le dossier `durable/`.

Avant cet accès, une première analyse (§2.1) portait seulement sur le moteur Factory du dépôt.

## 2. Analyse

### 2.1 Le moteur Factory (avant d'avoir le code durable)

Lecture de `RunService`, `FactoryFlowSelector`, `ForgeBmadFlowSelector`, `docs/factory-forge-bmad-flow-catalog-design.md`
et du `ScheduledPrompt` d'AgentOS. Conclusion : le moteur de run Factory est déjà générique (run parent,
sélecteur `reduce`/`next`, fragments versionnés, boucles bornées, escalade humaine, observateurs). La
proposition initiale (couche « campagne » et « sources » dans Factory) a été **retirée** après lecture de
coday-durable, qui fait déjà ce travail.

### 2.2 coday-durable tel qu'il était

Lu : `durable/README.md`, `durable/TEST-CHECKLIST.md`, `SweepService`, `Watch`, `Sweep`, `Incident`,
`ActionPlanner`, `FactoryClient`, `Notifier`, `JiraTickets`, l'agent `Durablay`.

- **Déclenchement** : une ScheduledPrompt AgentOS par watch appelle l'agent `Durablay`, qui appelle
  `run_log_sweep`. Pas de planificateur propre.
- **Durabilité** : un sweep par `(watchId, slot)` ; phases sauvegardées une à une
  (`RECONCILE → GATHER → GATE → DEDUPE → RANK → TRIAGE → PLAN → ACT → NOTIFY`) ; reprise après la dernière
  phase terminée.
- **Auto-réparation** : `ActionPlanner` repart de l'état des incidents, une action ratée est replanifiée.
- **Garde-fous** : plafonds par sweep et par jour, seuil de tempête, budget du juge, nettoyage des données
  sensibles, jamais de merge.
- **Actions** : ticket Jira (outils MCP Atlassian via AgentOS), workflow Factory `bug-fix` (avec clé
  d'idempotence), Slack, suivi jusqu'à la PR via `get_workflow`.
- **Propre à Datadog** : `DashboardTarget`, `LogSource`, champs log d'`Incident`, phase `GATHER`,
  `Fingerprinter`, `Scrubber`, questions du juge, actions limitées à `CREATE_TICKET` et `START_WORKFLOW`.

Découpage retenu : **Factory exécute, coday-durable supervise.**

### 2.3 Factory côté supervision

Benjamin a rappelé que l'intégration `FACTORY_WORKSTREAM` (`factory/tools/FACTORY_WORKSTREAM_HTTP_API.md`)
donne déjà `start_workflow`, `get_workflow`, `list_workflows`, `get_blockers`,
`get_required_human_actions` et `request_agent_retry` (une seule relance par étape). Aucune API Factory
n'est à créer.

## 3. Décisions

| # | Décision |
|---|---|
| D1 | Un seul moteur dans coday-durable ; les sources et les politiques de tri sont des adaptateurs. |
| D2 | Factory exécute, coday-durable supervise, uniquement via l'API workstream de Factory. |
| D3 | Slack en **sortie seulement**. Benjamin parle au superviseur dans **AgentOS**, pas dans Slack. |
| D4 | Les validations humaines restent dans Factory : coday-durable les signale, n'y répond jamais. |
| D5 | Pas de boucle de remédiation : la source Factory ne lance jamais de workflow, elle notifie ou demande une relance bornée. |
| D6 | Toutes les sources sont intégrées dès la conception (Datadog, Jira, TestRail, Factory, puis Kibana). |
| D7 | Les appels Jira passent par l'**API REST Jira Cloud v3**, exposée dans AgentOS par une intégration `HTTP_API` nommée `JIRA` (lecture et écriture), à la place des outils MCP Atlassian. Le mode MCP reste en secours. |
| D8 | Le cockpit coday-durable est aligné sur le design de Coday. |
| D9 | Benjamin saisit lui-même l'URL Jira dans l'UI et ajoute les intégrations à l'agent créé par l'agent Coday. |

## 4. Conception

Document : `durable/docs/generic-sources-design.md`.

- **Modèle** : `LogSource` → `WatchSource` (avec `kind`, `config`, curseur opaque) ; `LogGroup` → `Candidate` ;
  `Incident` → `WorkItem` (label Neo4j inchangé `DurableIncident`) ; `Watch.dashboard` → `Watch.origin` ;
  `lifecycle: RECURRING | FINITE` ; `notifyUser` ; statuts `BLOCKED` et `DONE`.
- **Points d'extension** : `SourceAdapter` (`inspect`, `gather`, `link`) et `TriagePolicy` (profils `LOG`,
  `TICKET`, `TEST_CASE`, `RUN`).
- **Sources prévues** : `DATADOG_LOGS` (existant), `JIRA`, `TESTRAIL` (liste finie), `FACTORY_RUNS`, `KIBANA` (plus tard).
- **Actions** : `CREATE_TICKET`, `START_WORKFLOW`, `TRANSITION_TICKET`, `COMMENT_TICKET`, `REQUEST_RETRY`, `NOTIFY`.
- **Supervision** (§4) : PR → `IN_REVIEW` ; attente humaine → `BLOCKED` + Slack ; blocage en liste blanche →
  `request_agent_retry` borné ; ticket sorti du filtre → arrêt du suivi ; watch finie → `COMPLETED`.
- **Slack** (§5) : sortie seulement, mention de `notifyUser`, message direct, un fil par élément.
- **Conversation** (§6) : nouvel agent `DurableSupervisor` (avancé, écritures confirmées) avec outils de
  lecture et de pilotage.
- **§7 bis Tranche de démo** : le scénario CSM (ci-dessous).
- **Plan de livraison** (§8) : 1 généralisation, 2 Jira, 3 supervision Factory, 4 Slack, 5 DurableSupervisor,
  6 TestRail, 7 cockpit, 8 Kibana.

## 5. Scénario de démo

> Je suis CSM, je crée un ticket de bug client sur un dashboard prévu à cet effet. coday-durable le détecte,
> le passe « en cours » dans Jira, lance le run dans Factory ; le run avance et se termine, la PR est ouverte,
> le ticket passe « Technical Review » dans Jira et un message Slack part sur un canal donné.

| Étape | Mécanisme |
|---|---|
| Détection | watch `JIRA` sur le JQL du filtre (+ `statusCategory != Done`), sweep chaque minute ou « Sweep now » |
| Prise en charge | profil `TICKET` : pas de juge, tout ticket du filtre est `CODE`, `jiraKey` posée d'emblée |
| « In Progress » | `TRANSITION_TICKET(onStart)` avant `START_WORKFLOW` (le workflow démarre même si la transition échoue) |
| Run Factory | `start_workflow bug-fix`, `ticket` = clé du ticket CSM |
| PR ouverte | RECONCILE lit `data.pullRequest` de `get_workflow` → `IN_REVIEW` |
| « Technical Review » | `TRANSITION_TICKET(onPullRequest)`, planifiée et exécutée dans le même sweep |
| Slack | message de PR sur `actions.slackChannel`, avec la clé du ticket et `<@notifyUser>` |

Limites connues : le workflow `bug-fix` se termine sur une étape humaine (`human-review`), le run reste donc
« en attente humaine » après la PR ; un run dure plusieurs minutes (3 agents, build, tests) ; le dépôt corrigé
doit déclarer `build` et `tests` dans `factory/verification.json`.

## 6. Implémentation

Tout le code a été écrit par Sway dans des sous-cases, sans shell. Seule l'étape 1 a été compilée et testée
(par Benjamin : `BUILD SUCCESSFUL`).

### 6.1 Étape 1 : généralisation sans changement de comportement — **build OK**

Sous `durable/durable-service/src/main/kotlin/io/whozoss/durable/` :

- Créés : `domain/Source.kt` (`WatchSource`, `SourceKind`, `TriageProfile`, curseurs, désérialiseur compatible),
  `domain/WorkItem.kt` (`WorkItem`, `EvidenceSample`, statuts, catégories, verdicts),
  `pipeline/SourceAdapter.kt` (`SourceAdapter`, `GatherPage`, `InspectResult`, registre `SourceAdapters`,
  `UnsupportedSourceKindException`), `pipeline/TriagePolicy.kt`, `pipeline/LogTriagePolicy.kt`,
  `datadog/DatadogLogsAdapter.kt`.
- Supprimé : `domain/Incident.kt` (remplacé par `WorkItem.kt`).
- Modifiés : `Watch.kt`, `Sweep.kt`, `Models.kt`, `SweepService.kt`, `WatchService.kt`, `RuleGate.kt`, `Ranker.kt`,
  `ActionPlanner.kt`, `EvidenceBrief.kt`, `SlackMessages.kt`, `Judge.kt`, `JevJudge.kt`, `OpenAiCompatibleJudge.kt`,
  `DashboardParser.kt`, `Neo4jStores.kt`, `Repositories.kt`, `JiraTickets.kt`, `AgentOsClient.kt`,
  `CockpitControllers.kt`, `Views.kt`.
- Tests : `domain/ReadCompatibilityTest.kt` et `store/LegacyDocuments.kt` ajoutés (lecture des anciennes données) ;
  `SweepServiceTest`, `JevJudgeTest`, `JiraTicketsTest`, `SlotAndPlannerTest`, `Neo4jStoresIntegrationTest`,
  `Fakes`, `InMemoryStores` adaptés.

Choix : champs génériques typés sur `Candidate`, champs de log dans `attributes` (avec des getters) ; champs lus
par le cockpit gardés typés sur `WorkItem` jusqu'à l'étape cockpit ; `BLOCKED` compte comme ouvert, `DONE`
comme fermé ; un kind sans adaptateur fait échouer le sweep proprement.

Risque signalé : un sweep interrompu pendant la migration perd les champs de log à plat de sa sauvegarde GATHER.

### 6.2 Tranche de démo backend — **non compilée**

- `jira/JiraAdapter.kt` : source `JIRA`.
  - Inspect : JQL brut, URL de filtre (`?filter=<id>` ou `/filters/<id>`), URL avec `jql=`. URL de dashboard
    seulement si `durable.jira.dashboard-tool` est renseigné, sinon erreur explicite.
  - Gather : `(<query>) [AND assignee = currentUser()] AND statusCategory != Done`, `ORDER BY` conservé,
    `maxResults` borné (`durable.jira.max-results`, défaut 50) ; un `Candidate` par ticket
    (`jira:<clé>`, `[clé] résumé`, description nettoyée, attributs statut/priorité/assignee).
  - Tickets sortis du filtre (`gone`) calculés dans le sweep, seulement sur une réponse complète et reconnue.
- `TicketTriagePolicy` (profil `TICKET`) : pas de juge ; élément né `TICKETED` ; `gone` → `MUTED` sauf s'il a
  un workflow.
- `TRANSITION_TICKET` : `RequiredAction.target`, `WatchActions.ticketTransitions {onStart, onPullRequest}`,
  `WorkItem.appliedTransitions`. Transition choisie par nom puis par statut cible (sans casse), idempotente,
  erreur listant les transitions disponibles sinon. Toujours exécutée en code.
- API cockpit : `POST /api/durable/inspect {kind, url, namespaceId}` → `InspectResult {origin, sources, ignored}` ;
  `GET /api/durable/source-kinds` ; `WatchInput.kind`, `sources`, `actions.ticketTransitions`, `actions.notifyUser`.
  `/api/durable/datadog/inspect` conservé.
- Slack : message de PR avec la clé du ticket et `<@notifyUser>`. `EvidenceBrief.title` garde le titre du ticket.
- `BugAnalyst` (les deux copies) : accepte un ticket client écrit par un humain.
- Tests : `JiraAdapterTest`, `JiraTransitionsTest`, `TicketPolicyAndPlannerTest`, `JiraSweepTest` (scénario
  complet sur fakes).
- Docs : `durable/README.md` (section source Jira), §7 bis du document de conception.

### 6.3 Cockpit : design Coday et multi-sources — **non compilé**

Tout sous `apps/durable-cockpit` :

- `project.json` (styles SCSS, `includePaths`, budgets relevés), `src/index.html` (Barlow, IBM Plex Mono,
  Material Icons), `src/styles.css` → `src/styles.scss`, favicon recolorée.
- Tokens Industry de Coday **copiés** (clair et sombre via `prefers-color-scheme`, `data-theme` comme Coday) :
  `colors.scss` n'applique ce thème que sous `agentos-shell`. Plus de couleur en dur.
- Composants `libs/design-system` réutilisés : `ds-section-header`, `ds-empty-state`, `ds-spinner`, `ds-icon-button`.
  Boutons, badges, tableaux, onglets, champs et cartes reproduits.
- `core/` : `models.ts`, `durable-api.service.ts` (`sourceKinds()`, `inspect()` avec replis), `labels.ts`,
  nouveaux `items.ts`, `inspect.ts`, `lists.ts`, `links.ts`.
- Vues : `shell.component.ts` (barre du haut style AgentOS), `shared/pills.ts`, liste des watches, formulaire
  (type de source d'abord, Jira : URL ou JQL, JQL éditable, « seulement mes tickets », transitions, `notifyUser`),
  détail, page d'élément (badge de source, clé Jira cliquable, champs log seulement s'ils existent), connexions.
- Specs : `watch-detail.spec.ts` mis à jour, `core/items.spec.ts` ajouté.
- Différences restantes avec Coday : pas de sélecteur de thème, pas de sidebar, tableaux défilants sur mobile.

### 6.4 Jira par l'API REST (intégration `HTTP_API` `JIRA`) — **non compilé**

- Spec réduite : `durable/agentos-config/specs/jira-cloud-v3.yaml` (7 opérations : `searchIssues`, `getIssue`,
  `getTransitions`, `getMyself` en lecture ; `doTransition`, `addComment`, `createIssue` en écriture).
- Intégration : `durable/agentos-config/integrations/JIRA.yaml` (`baseUrl` du site, `allowMutations`,
  Auth Setting `JIRA_BASIC` par utilisateur, `keepPaths` sur la recherche). Au niveau namespace.
- `tracker/JiraApi.kt` (interface, `JiraResult`), `RestJiraApi.kt` (défaut), `McpJiraApi.kt` (ancien chemin),
  `JiraApiConfiguration.kt` (`durable.jira.mode: rest|mcp`), `AdfText.kt` (texte → ADF : paragraphes,
  `hardBreak`, blocs de code).
- `JiraTickets`, `JiraTransitions`, `JiraAdapter` passent par `JiraApi`. `JiraJson` : types publics, lecture de
  `hardBreak`. Propriétés `*Tool` supprimées (noms dérivés `<intégration>__<operationId>`) ; `cloudId` lu
  seulement en mode `mcp` ; `DURABLE_JIRA_SITE_URL` pour les liens.
- Mapping : `searchIssues {jql, fields, maxResults}`, `getIssue {issueIdOrKey, fields}`,
  `getTransitions {issueIdOrKey}`, `doTransition {issueIdOrKey, body:{transition:{id}}}`,
  `addComment {issueIdOrKey, body:{body:<ADF>}}`, `createIssue {body:{fields:{…}}}`. Réponse tronquée refusée.
- Agents : `BugAnalyst`, `BugReviewer` → `JIRA: [searchIssues, getIssue]` ; `Durablay` (mode agent) →
  `JIRA: [createIssue]`.
- Tests : `RestJiraApiTest`, `AdfTextTest` ajoutés ; fakes et tests Jira adaptés.
- Docs : README (« Jira through AgentOS »), `TEST-CHECKLIST.md` (étape 1 : `JIRA__getMyself` puis
  `JIRA__getTransitions`), `openapi/durable-agent-http-api.yaml` (mention `JIRA`).

### 6.5 Modification sous `agentos/`

Une seule : `agentos/agentos-service/src/main/resources/application.yml`, enregistrement d'app `coday-durable`.
Ajouts : `${AGENTOS_APP_CODAY_DURABLE_JIRA_REST:JIRA}__*`, et les outils MCP `getTransitionsForJiraIssue`,
`transitionJiraIssue`, `getJiraIssue`, `addCommentToJiraIssue` (mode `mcp`). Outils ATLASSIAN et DATADOG
existants conservés.

### 6.6 Non touché

`factory/`, `libs/`, `apps/client`. Les modifications en cours de Benjamin sur
`datadog/McpDatadogClient.kt` et son test sont intactes.

## 7. État de vérification

| Lot | Compilé | Testé |
|---|---|---|
| 6.1 Généralisation | oui | oui (build Gradle complet) |
| 6.2 Tranche démo backend | non | non |
| 6.3 Cockpit | non | non |
| 6.4 Jira REST | non | non |

Commandes à lancer :

```bash
cd durable && ./gradlew :durable-service:build
npx nx build durable-cockpit && npx nx lint durable-cockpit && npx nx test durable-cockpit
```

Points à surveiller au build : patchs multiples sur `SweepService`, `WatchService`, `JiraJson`, `Fakes` ;
import de la barrel `@whoz-oss/design-system` dans le cockpit (`includePaths`).

## 8. À vérifier en réel (avant la démo)

1. L'intégration `JIRA` se charge (7 outils) avec le spec copié dans `<configPath>/specs/`.
2. L'authentification Basic (`JIRA_BASIC`) fonctionne en appel d'app : `JIRA__getMyself`. Une doc d'AgentOS
   laisse un doute sur les credentials statiques.
3. `JIRA__getTransitions` sur un ticket de démo : noms exacts de « In Progress » et « Technical Review », et
   transitions directes depuis les statuts concernés.
4. Réponse réelle de `search/jql` (pagination `isLast`/`nextPageToken`, dates `+0000`, taille avec descriptions).
5. `createIssue` avec une description ADF (mode Datadog → ticket).
6. Chaîne Factory : worktree, `build`/`tests` déclarés, `open-pr` en brouillon, `pullRequest` dans `get_workflow`.
7. Message Slack (`DURABLE_SLACK_BOT_TOKEN`, canal, `notifyUser`).

## 9. Configuration de la watch de démo

- Source : Jira, URL du filtre du dashboard CSM (saisie dans l'UI).
- Mode `FIX`, workflow `bug-fix`.
- `ticketTransitions` : `onStart: "In Progress"`, `onPullRequest: "Technical Review"` (noms exacts du workflow Jira).
- Canal Slack, `notifyUser` = identifiant Slack de Benjamin.
- Agent créé par l'agent Coday : intégration `CODAY_DURABLE` (`run_log_sweep`), id dans
  `DURABLE_AGENTOS_AGENT_CONFIG_ID` ou sur la watch.
- Agents Factory `BugAnalyst`, `BugFixer`, `BugReviewer` dans le namespace des workflows, avec `FACTORY_WORKER`,
  et `JIRA: [searchIssues, getIssue]` pour BugAnalyst et BugReviewer.
- Variables coday-durable : `DURABLE_JIRA_MODE=rest` (défaut), `DURABLE_JIRA_SITE_URL`, `FACTORY_URL`,
  `AGENTOS_URL`, `DURABLE_SLACK_BOT_TOKEN`.

## 10. Suite

1. Faire compiler et passer les tests des lots 6.2 à 6.4 (et le build du cockpit).
2. Répétition à blanc : `TEST-CHECKLIST.md` (connexions, appels Jira à la main, puis un ticket de bout en bout).
3. Étapes suivantes du plan : supervision Factory (`FactoryRunsAdapter`, `REQUEST_RETRY`, `BLOCKED`), Slack
   (message direct, fils par élément), agent `DurableSupervisor`, TestRail (watch finie, workflow
   `test-migration` côté Factory), Kibana.
4. Commiter par lot sur `feat/coday-durable`, pousser seulement sur `backup`.
