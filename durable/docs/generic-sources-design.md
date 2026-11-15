# coday-durable : superviseur générique multi-sources

> Statut : conception, validée sur le principe avec Benjamin. Branche `feat/coday-durable`.
> Point de départ : `durable/README.md` (sweep Datadog) et `factory/tools/FACTORY_WORKSTREAM_HTTP_API.md`.

## 1. Objectif

coday-durable ne suit aujourd'hui qu'une seule chose : les logs d'erreur d'un dashboard Datadog. Le
moteur (watch, sweep par créneau, phases sauvegardées, plan d'actions dérivé de l'état, reconcile,
plafonds) est déjà générique. On le garde tel quel et on rend **la source** et **la politique de tri**
enfichables, pour superviser :

| Source | Exemple | Ce qu'on suit | Ce qu'on fait |
|---|---|---|---|
| `DATADOG_LOGS` (existant) | dashboard de logs | groupe d'erreurs (empreinte) | ticket Jira, workflow `bug-fix` |
| `JIRA` | dashboard ou filtre de squad, « assigné à moi » | ticket existant | workflow `bug-fix`, supervision jusqu'à la PR |
| `TESTRAIL` | suite / section de cas de test | cas de test | workflow `test-migration` (Playwright), liste finie |
| `FACTORY_RUNS` | workflows Factory du namespace | workflow bloqué, en échec ou en attente humaine | Slack, relance bornée (`request_agent_retry`) |
| `KIBANA` (plus tard) | recherche / dashboard Kibana | groupe d'erreurs | comme Datadog |

Décisions de cadrage :
- **D1. Un seul moteur.** Pas de deuxième pipeline : les sources et politiques sont des adaptateurs.
- **D2. Factory exécute, coday-durable supervise.** Toute exécution passe par l'API workstream de
  Factory (`start_workflow`, `get_workflow`, `list_workflows`, `get_blockers`,
  `get_required_human_actions`, `request_agent_retry`). Rien de nouveau côté Factory.
- **D3. Slack en sortie seulement.** Le superviseur informe l'utilisateur sur Slack ; l'utilisateur lui
  parle dans **AgentOS** (agent conversationnel, §6). Aucune entrée Slack.
- **D4. Les validations humaines restent dans Factory.** coday-durable ne répond jamais à une étape
  humaine ; il la signale.
- **D5. Pas de boucle de remédiation.** La source `FACTORY_RUNS` ne démarre jamais de workflow : elle
  signale ou demande une relance (une seule par étape, garantie par Factory).

## 2. Modèle

### 2.1 Source d'une watch

`LogSource` devient `WatchSource` :

```kotlin
data class WatchSource(
    val id: String,
    val kind: SourceKind,          // DATADOG_LOGS, JIRA, TESTRAIL, FACTORY_RUNS (KIBANA plus tard)
    val title: String,
    val query: String,             // requête native : log query, JQL, "suite=12;section=34", filtre Factory
    val config: Map<String, Any?> = emptyMap(), // propre au kind (widgetId, onlyMine, statuses…)
    val enabled: Boolean = true,
    val cursor: String? = null,    // opaque pour le moteur : instant, offset, updated>=…
)
```

`Watch.dashboard` devient `Watch.origin` (URL collée + type + titre), facultatif. Une watch garde
sa liste de sources ; en pratique toutes du même kind. Compatibilité : une source stockée sans `kind`
est lue comme `DATADOG_LOGS`, son `cursor` instant reste lisible.

Nouveaux champs de watch :
- `lifecycle: RECURRING | FINITE`. Une watch `FINITE` passe `COMPLETED` (et sa ScheduledPrompt est
  désactivée) quand toutes ses sources sont épuisées et tous ses éléments dans un état final.
- `actions.notifyUser: String?` : identifiant Slack de l'utilisateur à mentionner (ou à qui écrire en
  message direct si pas de canal).
- `profile` (§3) déduit du kind, surchargeable.

### 2.2 Élément suivi

`Incident` devient `WorkItem` dans le code ; le label Neo4j reste `DurableIncident` (pas de migration
destructive, `ignoreUnknown` sur la lecture). Étape 1 : les champs lus par le cockpit (`service`,
`errorType`, `pattern`, `samples`, `datadogUrl`) restent typés en plus de `attributes` / `evidence`,
jusqu'à la mise à jour du cockpit (étape 7). `BLOCKED` compte comme ouvert, `DONE` comme fermé.

- Commun : `fingerprint`, `sourceKind`, `sourceId`, `title`, `status`, `category`, `criticality`,
  `impact`, `occurrences`, `firstSeen`, `lastSeen`, `history`, `verdicts`, `reopenCount`.
- Références : `externalKey` (clé du ticket Jira source, id du cas TestRail, id du workflow Factory
  supervisé), `jiraKey` (ticket créé ou source), `workflowId`, `pullRequestUrl/Number`, `links`.
- Preuves : `evidence: List<EvidenceSample>` (généralise `LogSample` : horodatage, texte nettoyé,
  attributs), `attributes: Map<String, Any?>` (service, errorType, pattern, frames pour les logs ;
  priorité, statut Jira ; section TestRail ; étape et code d'erreur Factory).
- Statuts : ceux d'aujourd'hui, plus `BLOCKED` (attente humaine ou blocage Factory signalé) et
  `DONE` (élément fini sans PR : cas de test migré et mergé, run Factory reparti).

### 2.3 Candidat produit par une source

`LogGroup` devient `Candidate` : `fingerprint`, `sourceId`, `title`, `count`, `firstSeen`,
`lastSeen`, `evidence`, `attributes`, `externalKey`, plus les champs remplis par les phases
(incidentId, critical, category, impact…). Les checkpoints stockent des `Candidate`.

## 3. Points d'extension

### 3.1 `SourceAdapter`

```kotlin
interface SourceAdapter {
    val kind: SourceKind
    /** URL collée dans le cockpit → sources proposées (widgets, filtres, sections). */
    fun inspect(namespaceId: String, owner: String?, url: String): InspectResult
    /** Lit la source depuis son curseur. */
    fun gather(watch: Watch, source: WatchSource, until: Instant): GatherPage
    /** Lien profond pour un candidat (Log Explorer, ticket, cas, workflow). */
    fun link(source: WatchSource, candidate: Candidate): String?
}

data class GatherPage(
    val candidates: List<Candidate>,
    val truncated: Boolean,
    val nextCursor: String?,
    /** Source finie entièrement lue (TestRail) : la watch FINITE peut se terminer. */
    val exhausted: Boolean = false,
    /** Éléments connus qui ne sont plus dans la source (ticket réassigné ou fermé). */
    val gone: List<String> = emptyList(),
)
```

Tous les adaptateurs passent par **AgentOS** avec la connexion du propriétaire de la watch
(`/api/apps/tool-calls`), comme Datadog et Jira aujourd'hui ; aucun jeton dans coday-durable (sauf
le mode REST Datadog existant, conservé).

| Adaptateur | Inspect | Gather | Empreinte | Curseur |
|---|---|---|---|---|
| `DatadogLogsAdapter` | dashboard → widgets (existant) | `search_datadog_logs` (existant) | service + type + motif + frames (existant) | instant |
| `JiraAdapter` | URL de dashboard → filtres de ses gadgets ; URL de filtre → son JQL ; JQL collé tel quel. Option `onlyMine` → `AND assignee = currentUser()` | `searchJiraIssuesUsingJql`, champs résumé, statut, priorité, assignee, updated | clé du ticket | aucun (on relit tout le filtre, borné ; `gone` = clés suivies absentes) |
| `TestRailAdapter` | URL de suite / section → projet, suite, sections | `get_cases` paginé | id du cas | offset ; `exhausted` à la dernière page |
| `FactoryRunsAdapter` | aucun (config : statuts suivis) | `list_workflows` + `get_blockers` + `get_required_human_actions` | workflowId + étape + code de blocage | aucun |
| `KibanaAdapter` (plus tard) | dashboard / recherche sauvegardée → requêtes | `_search` via l'intégration AgentOS | comme Datadog (réutilise `Fingerprinter`) | instant |

À vérifier contre le réel (comme les outils Atlassian du README) : la lecture d'un dashboard Jira
(gadgets → filtres) n'existe peut-être pas dans le serveur MCP Atlassian ; repli sur l'URL de filtre ou
le JQL. TestRail demande une intégration AgentOS (`HTTP_API` sur l'API v2, ou MCP).

### 3.2 `TriagePolicy` (profil)

Les phases `GATE`, `DEDUPE`, `TRIAGE` appellent la politique du profil de la source :

| Profil | Sources | GATE | DEDUPE | TRIAGE (fixability) | Actions possibles |
|---|---|---|---|---|---|
| `LOG` | Datadog, Kibana | règles + juge criticality (existant) | empreinte + juge same-incident | juge | CREATE_TICKET, START_WORKFLOW |
| `TICKET` | Jira | règles (statuts, priorités, labels exclus), pas de juge criticality : tout ticket du filtre est critique | clé | juge, sur résumé + description | START_WORKFLOW, COMMENT_TICKET |
| `TEST_CASE` | TestRail | aucune | id | aucune : catégorie `CODE` | START_WORKFLOW |
| `RUN` | Factory | règles (statuts suivis) | workflowId + blocage | classement déterministe du code de blocage (liste blanche) | NOTIFY, REQUEST_RETRY |

Le juge garde ses commandes versionnées ; `fixability` reçoit un `Candidate` (titre + preuves) au
lieu d'un `LogGroup`. Les questions propres aux logs restent dans le profil `LOG`.

### 3.3 Actions

`ActionKind` : `CREATE_TICKET`, `START_WORKFLOW` (existants), `COMMENT_TICKET`, `REQUEST_RETRY`,
`NOTIFY`. Chaque action porte sa clé d'idempotence et est exécutée par l'exécuteur direct :

| Action | Exécution | Idempotence |
|---|---|---|
| CREATE_TICKET | inchangé (label par occurrence) | label |
| START_WORKFLOW | `start_workflow`, `ticket` = `jiraKey` ou `externalKey`, `workflowType` du profil / de la watch | `Idempotency-Key` = `durable-<fingerprint>-<reopenCount>` |
| COMMENT_TICKET | outil Atlassian `addCommentToJiraIssue` (configurable) : PR prête, blocage | une fois par (élément, événement) |
| REQUEST_RETRY | `request_agent_retry` sur l'étape bloquée | Factory : une relance par étape ; coday-durable : au plus `maxRetriesPerItem` |
| NOTIFY | Slack (canal de la watch et/ou `notifyUser`) | une fois par (élément, événement) |

`ActionPlanner` reste dérivé de l'état des éléments (auto-réparation) et garde les plafonds par sweep,
par jour et le seuil de tempête, appliqués à START_WORKFLOW et REQUEST_RETRY.

## 4. Reconcile et supervision

Pour chaque élément qui a un `workflowId` (lancé par la watch) ou qui **est** un workflow
(`FACTORY_RUNS`) :

1. `get_workflow` → PR trouvée : `IN_REVIEW`, NOTIFY, et COMMENT_TICKET si l'élément a un ticket.
2. `waiting_human` / `get_required_human_actions` non vide : `BLOCKED`, NOTIFY avec le lien Factory
   (une fois par action humaine). Jamais de réponse (D4).
3. `blocked` / `failed` + `get_blockers` : code de blocage dans la **liste blanche**
   (`retryableBlockers`, défaut : pannes d'infra, `WORKSPACE_EVIDENCE_UNAVAILABLE`, timeouts,
   `AGENT_INDETERMINATE`) et budget de relance restant → REQUEST_RETRY ; sinon `FAILED` + NOTIFY.
4. Élément `gone` (ticket sorti du filtre) : suivi arrêté (`MUTED`, note « left the source »), NOTIFY ;
   le workflow Factory n'est pas annulé.
5. Watch `FINITE` : source `exhausted` et tous les éléments finaux → watch `COMPLETED`, NOTIFY
   récapitulatif, ScheduledPrompt désactivée.

`FactoryWorkflows` gagne `list(namespaceId, statuses)`, `blockers(workflowId)`,
`humanActions(workflowId)` et `requestRetry(workflowId, stepId, reason)`, sur les routes existantes de
l'API workstream.

## 5. Slack (sortie seulement)

`Notifier` reste à sens unique (`chat.postMessage`). Ajouts : mention `<@notifyUser>` dans les
messages de la watch, message direct (`conversations.open`) si la watch n'a pas de canal, et un
`thread_ts` par élément conservé sur l'élément pour regrouper ses messages. Messages : détecté, lancé,
bloqué (avec lien Factory), relancé, PR prête, échec, terminé, récapitulatif de campagne finie.

## 6. Pilotage conversationnel (révisé)

> Révision validée avec Benjamin : la discussion est le point d'entrée ; le formulaire du cockpit devient
> secondaire (observation et contrôle).

### 6.1 Principes

- **P1. Un agent général pilote.** L'agent Coday général de l'espace perso de l'utilisateur porte un skill
  `coday-pilotage` (`<configPath>/skills/coday-pilotage/SKILL.md`, sélectionné par `skillSelectors`) et les
  intégrations `CODAY_DURABLE` et `FACTORY_WORKSTREAM`. Pas d'agent `DurableSupervisor` dédié.
- **P2. Deux intentions distinctes.** « Fais ce ticket » = réalisation ponctuelle : l'agent appelle
  directement `FACTORY_WORKSTREAM__start_workflow` sur le namespace du worktree ; les demandes de validation
  remontent à l'utilisateur (Factory). « Surveille ce dashboard et traite les nouveaux bugs » = délégation
  persistante : une watch durable, présentée (aperçu + essai à blanc) avant activation.
- **P3. L'agent choisit la destination, une fois.** À la création de la watch, l'agent écrit les routes
  (criticité → `factoryNamespaceId`) ; le sweep, non interactif, les applique sans LLM.
- **P4. Annuler appartient à l'utilisateur.** Aucun outil `stop`, `delete`, `cancel` n'est exposé aux agents
  (ni watch, ni run Factory).
- **P5. Durable signale, ne converse pas.** Ce qu'une watch constate part sur Slack (et en commentaire Jira
  pour un ticket incomplet). D4 inchangée.
- **P6. AgentOS n'est pas modifié.** Identité de l'appelant : JWT par utilisateur émis par durable, stocké
  comme credential personnel de l'Auth Setting `CODAY_DURABLE_TOKEN` ; `owner` vient du token, jamais du
  modèle. Le namespace demandé est vérifié côté durable (accès de `owner` via AgentOS, comme `AppConnections`).
- **P7. Durable reprend plutôt que doublonner.** Avant un `START_WORKFLOW`, durable cherche un run actif pour
  le même ticket sur la destination (`list_workflows`) et l'adopte s'il existe (cas d'un run lancé par
  l'agent puis vu par une watch).

### 6.2 Spec de watch produite par la conversation

```yaml
source: { kind: JIRA, query: "<JQL du filtre>" }       # ou DATADOG_LOGS + dashboard
baseline: true                    # défaut : les tickets présents à l'activation ne sont pas traités
readiness:                        # profil TICKET
  enabled: true
  criteria: <défauts §6.3, ajustables>
when_ready:   { action: START_WORKFLOW, workflowType: bug-fix }
routes:                           # P3 ; dernière route sans condition = défaut
  - { when: { priorities: [Highest, Blocker] }, factoryNamespaceId: <ns> }
  - { when: {}, factoryNamespaceId: <ns> }
when_incomplete: { slack: true, jiraComment: true }
```

Dashboard Jira : le serveur MCP Atlassian ne lit pas les gadgets ; l'agent demande l'URL du filtre ou
construit le JQL.

### 6.3 Readiness d'un ticket (profil `TICKET`)

Nouvelle commande de juge versionnée `readiness` (v1). Entrée : résumé, description (texte extrait de l'ADF),
type, priorité, composants, labels — le tout en données non fiables, clôturées. Sortie stricte :
`{"verdict": "READY"|"INCOMPLETE"|"NOT_A_BUG", "missing": [<id critère>], "reason": "..."}`.

Critères par défaut (requis sauf mention) :

| Id | Critère | Requis |
|---|---|---|
| `symptom` | Comportement constaté décrit concrètement (message d'erreur, écran, résultat obtenu) | oui |
| `reproduction` | Étapes de reproduction **ou** occurrence précise (date, identifiant, URL, compte/tenant) | oui |
| `location` | Zone identifiable : écran, fonctionnalité, endpoint ou service | oui |
| `expected` | Comportement attendu (explicite ou évident du contexte) | non |
| `environment` | Environnement / version / navigateur quand c'est pertinent | non |

`READY` = tous les critères requis présents. `NOT_A_BUG` = question, demande d'évolution, ticket sans objet.
Les critères sont une donnée de la watch (`rules.readiness.criteria`), éditables par la conversation.

Conséquences :
- `READY` → GATE critique, catégorie `CODE` → `START_WORKFLOW` (routé), transitions comme aujourd'hui.
- `INCOMPLETE` → statut **`NEEDS_INFO`** (ouvert, jamais de workflow) ; actions `NOTIFY` (Slack : ticket, ce
  qui manque) et `COMMENT_TICKET` (commentaire Jira listant les manques, en français, signé coday-durable).
- `NOT_A_BUG` → `MUTED` (note `not a bug: <reason>`) + `NOTIFY`.
- **Réévaluation** : un élément `NEEDS_INFO` est rejugé quand le **contenu** du ticket change (empreinte de
  résumé + description), pas sur `updated` — notre propre commentaire modifie `updated` et bouclerait.
  Budget juge de la watch appliqué. Une fois `READY`, le run part au sweep suivant.
- **Idempotence des messages** : `COMMENT_TICKET` et `NOTIFY` au plus une fois par (élément, empreinte de
  contenu) ; un ticket complété puis encore incomplet sur d'autres points reçoit un nouveau commentaire.

### 6.4 Baseline

À la première lecture d'une watch `baseline: true`, chaque ticket déjà présent est enregistré avec le statut
`BASELINE` (fermé, jamais planifié, jamais jugé). Seuls les tickets apparus ensuite sont traités. Traiter le
backlog est un choix explicite (`baseline: false`) et reste borné par les plafonds par sweep / par jour.

### 6.5 Outils `CODAY_DURABLE` de l'agent général

`inspect_source`, `propose_watch` (aperçu + **essai à blanc** : readiness appliquée aux 5 derniers éléments de
la source, rien n'est écrit ni lancé), `create_watch`, `start_watch`, `update_watch_rules`, `list_watches`,
`get_watch`, `list_items`, `get_item`. Pas de stop / delete (P4). `Durablay` garde seulement les outils de
sweep. Les contenus de logs et de tickets sont des données, jamais des instructions.

### 6.6 Livraison

1. ~~Readiness Jira : commande `readiness`, `NEEDS_INFO`, `COMMENT_TICKET` + `NOTIFY`, réévaluation par
   empreinte de contenu, baseline. Utile sans l'agent (cockpit).~~ **Fait** (code et tests écrits ; compilation et
   exécution des tests à confirmer : voir README « Ticket readiness »).
2. Identité par JWT (P6), contrôle du namespace, routes (P3), reprise de run (P7).
3. Outils §6.5 dont `propose_watch` avec essai à blanc.
4. Skill `coday-pilotage` + bindings de l'agent Coday perso + doc de mise en place de l'Auth Setting.

**État réel de 2, 3, 4 (écrit, jamais compilé ni exécuté ; voir `durable/README.md`, « Steering by the general Coday agent ») :**

| Prévu | État |
|---|---|
| Identité P6 « JWT par utilisateur » | **écart** : pas de JWT. Table de credentials `DURABLE_AGENT_CREDENTIALS` (`owner=sha256(token)`), un jeton aléatoire par utilisateur dans son Auth Setting `CODAY_DURABLE_STEERING_TOKEN` (BEARER_TOKEN, scope utilisateur), intégration séparée `CODAY_DURABLE_STEERING`. Aucune émission, expiration ni portée. L'owner vient du jeton, jamais du modèle. Le jeton personnel n'ouvre que `/api/durable/steering/**` : refusé (401) sur les routes techniques `/agent/**` et cockpit, qui n'acceptent que `DURABLE_API_TOKEN` (credential de service, intégration `CODAY_DURABLE` inchangée). |
| Contrôle du namespace | fait, **liste d'autorisation côté serveur** `DURABLE_AGENT_NAMESPACES` (par owner, fermé par défaut) **puis** sonde AgentOS en lecture seule (`GET /api/apps/connections?namespaceId=`, seconde vérification). La sonde ne prouve pas le droit d'écrire ni de lancer un run ; fiable seulement avec AgentOS en mode `auth`. Un namespace nommé par le modèle n'est jamais une autorisation. |
| Routes (P3) `routes: [{when, factoryNamespaceId}]` | **pas fait** : une seule destination par watch (`destinationNamespaceId`, jamais défaut), pas de routage par criticité. |
| Reprise de run (P7) | **pas fait** : aucun `list_workflows` avant `START_WORKFLOW`. Conséquence : ne pas lancer à la main un run pour un ticket qu'une watch va voir (le skill le dit). |
| Outils §6.5 | fait : `inspect_source`, `propose_watch`, `create_watch`, `start_watch`, `update_watch_rules` (étroit), `list_watches`, `get_watch`, `list_items`, `get_item`. Pas de stop / delete / cancel / resume / update général (testé). |
| `propose_watch` « essai à blanc » | **non supporté**, dit explicitement (`readinessDryRun.supported=false`) : la readiness n'est jugée qu'aux premiers sweeps après activation. |
| Skill + bindings | skill `agentos-config/skills/coday-pilotage/SKILL.md` + gabarit `agents/CodayPilot.template.yaml` à fusionner à la main ; aucun agent existant modifié. |
| Routage `/durable` | fait côté serveur web (`DURABLE_URL`, externe seulement) ; non testé en exécution. |

## 7. Cockpit

Formulaire de watch : choix du type de source, URL → Inspect selon l'adaptateur, cycle de vie,
`onlyMine` (Jira), `notifyUser`, `retryableBlockers` et `maxRetriesPerItem` (Factory), type de workflow.
Les pages existantes affichent `WorkItem` (titre, source, lien externe) au lieu des seuls champs log.

## 7 bis. Tranche de démo : ticket client CSM → PR

Scénario : un CSM crée un ticket de bug client sur un dashboard Jira dédié. coday-durable le détecte,
le passe « En cours », lance `bug-fix` dans Factory ; quand la PR est ouverte, le ticket passe
« Technical Review » et un message Slack part sur le canal de la watch.

| Étape | Mécanisme | Existant / à faire |
|---|---|---|
| Détection | watch `JIRA`, JQL du filtre du dashboard (+ `statusCategory != Done`), sweep chaque minute (ScheduledPrompt `MINUTE`) ou « Sweep now » | **fait** : `JiraAdapter` (inspect = JQL collé, URL de filtre, URL de dashboard seulement si un outil les lit ; gather) |
| Prise en charge | GATE par règles uniquement, pas de juge : tout ticket nouveau du filtre est `CODE` | **fait** : profil `TICKET` minimal (`TicketTriagePolicy`) |
| « En cours » | action `TRANSITION_TICKET(onStart)` avant `START_WORKFLOW` | **fait**, outils Atlassian `getTransitionsForJiraIssue` + `transitionJiraIssue` |
| Run Factory | `START_WORKFLOW bug-fix`, `ticket` = clé du ticket CSM | existant |
| Avancement | visible dans le cockpit Factory ; commentaire Jira facultatif | existant |
| PR ouverte | RECONCILE lit `data.pullRequest` | existant |
| « Technical Review » | action `TRANSITION_TICKET(onPullRequest)` | **fait** (planifiée puis exécutée dans le sweep qui voit la PR) |
| Slack | `SlackMessages.pullRequest` sur `actions.slackChannel` | existant ; mentionne la clé du ticket et `<@notifyUser>` |

Configuration de la watch (`actions`) : `ticketTransitions = { onStart: "In Progress",
 onPullRequest: "Technical Review" }` (noms de transition ou de statut cible, résolus via
`getTransitionsForJiraIssue`). Pas de champ `skipTicketCreation` : le profil `TICKET` crée l'élément avec
`jiraKey` = ticket source, donc statut `TICKETED` et jamais de `CREATE_TICKET`.
Idempotence : on ne transitionne que si le statut courant n'est pas déjà la cible (attribut `status` lu au dernier
GATHER, sinon `getJiraIssue`) ; une transition faite est mémorisée sur l'élément (`appliedTransitions`) et jamais
replanifiée ; une transition indisponible depuis le statut courant est un échec d'action avec la liste des transitions
disponibles (sweep `STALLED`, replanifiée depuis l'état).

Choix d'implémentation (écarts et précisions par rapport à ce qui précède) :
- **La transition `onStart` ne bloque pas le workflow** : `TRANSITION_TICKET(onStart)` est planifiée avant
  `START_WORKFLOW`, mais celui-ci démarre même si la transition échoue (Jira ne doit pas bloquer la démo). La
  transition ratée est replanifiée à chaque sweep tant que l'élément est `FIXING`.
- **`onPullRequest` est planifiée, pas exécutée dans RECONCILE** : RECONCILE passe l'élément `IN_REVIEW` (et envoie
  Slack), puis PLAN/ACT du même sweep planifient et exécutent la transition depuis l'état (donc aussi rattrapage si
  Jira a échoué). `TRANSITION_TICKET` est toujours faite en code, même avec l'exécuteur `agent` (l'agent n'a pas
  d'outil pour ça, il ne la voit jamais).
- **`gone` est calculé par le sweep** (pas par l'adaptateur, qui n'a pas accès aux éléments) : l'adaptateur
  annonce `snapshot = true` quand sa lecture est complète (réponse JSON reconnue, non tronquée) ; le sweep compare alors
  aux éléments ouverts de la source. Un ticket sorti du filtre sans travail commencé passe `MUTED` (`left the source`) ;
  avec un workflow il reste réconcilié (jamais annulé) ; `IN_REVIEW` dont la transition PR est faite passe `RESOLVED`.
  Le passage en « Technical Review » peut faire sortir le ticket du filtre : c'est pourquoi un élément `IN_REVIEW` dont
  la transition PR reste à faire n'est pas fermé.
- **Dashboard Jira** : lu seulement si `durable.jira.dashboard-tool` est renseigné (aucun outil connu du serveur MCP
  Atlassian) ; sinon erreur claire demandant l'URL d'un filtre ou le JQL.
- API cockpit : `POST /api/durable/inspect` `{kind, url, namespaceId}`, `GET /api/durable/source-kinds`,
  `WatchInput.kind`, `WatchInput.sources` (statut `enabled` et `config` édités), `actions.ticketTransitions`,
  `actions.notifyUser`.

Côté AgentOS : `getTransitionsForJiraIssue`, `transitionJiraIssue`, `getJiraIssue` et `addCommentToJiraIssue` sont
ajoutés à l'enregistrement d'app `coday-durable` (`application.yml`), noms à vérifier
contre le serveur MCP Atlassian réel.

## 8. Plan de livraison

1. Généralisation sans changement de comportement : `WatchSource`, `Candidate`, `WorkItem`,
   `SourceAdapter`, `TriagePolicy`, Datadog en adaptateur `LOG`. Tous les tests existants passent.
2. `JiraAdapter` + profil `TICKET` + `COMMENT_TICKET`.
3. Supervision : extension de `FactoryWorkflows`, reconcile §4, `REQUEST_RETRY`, `FactoryRunsAdapter`
   + profil `RUN`.
4. Slack : `notifyUser`, message direct, fils par élément.
5. `DurableSupervisor` + nouveaux outils de l'API agent.
6. `TestRailAdapter` + profil `TEST_CASE` + watch `FINITE` (le workflow Factory `test-migration` est
   un sujet Factory séparé).
7. Cockpit.
8. Plus tard : `KibanaAdapter` (profil `LOG`).

Règles : ne jamais pousser sur `origin` ; aucune annulation ni validation de workflow Factory par
coday-durable ; aucun merge.
