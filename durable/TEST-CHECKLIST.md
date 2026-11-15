# coday-durable — checklist du premier vrai test

Branche `feat/coday-durable` (dépôt my_coday). Tout passe en tests automatiques, mais rien n'a encore
tourné contre un vrai AgentOS, Factory, Jira, GitHub, Slack, Datadog ou jev. Ce fichier liste quoi
paramétrer, quoi vérifier et dans quel ordre tester.

Ports par défaut : AgentOS `8124`, Factory `8141`, coday-durable `8142` (cockpit sur `/durable/`).

## 1. Paramétrage

### Secrets partagés (désactivés pour les essais)

Par défaut `AGENTOS_APPS_REQUIRE_KEY=false` : AgentOS reconnaît l'app à son nom
(`X-AgentOS-App-Name`, envoyé d'office par coday-durable et Factory), aucune clé à configurer.
Les outils autorisés, les namespaces et les droits de l'utilisateur restent vérifiés.
Pour réactiver les clés : `AGENTOS_APPS_REQUIRE_KEY=true` et les valeurs ci-dessous.

| Valeur | Côté AgentOS | Côté app |
|---|---|---|
| clé de coday-durable | `AGENTOS_APP_CODAY_DURABLE_KEY` | `DURABLE_AGENTOS_APP_KEY` |
| clé de Factory | `AGENTOS_APP_FACTORY_KEY` | `FACTORY_AGENTOS_APP_KEY` |

Avec `AGENTOS_APPS_REQUIRE_KEY=true`, une clé vide désactive l'app (401 côté AgentOS).

### AgentOS

- [ ] `AGENTOS_GIT_WORKSPACES_ENABLED=true` (sinon pas de worktree par case, donc pas de branche ni de PR).
- [ ] (Seulement si `AGENTOS_APPS_REQUIRE_KEY=true`) les deux clés ci-dessus.
- [ ] Le namespace des workflows est associé au dépôt GitHub à corriger (intégration `GIT`).
- [ ] Le namespace de destination Factory (watch → `actions.factoryNamespaceId`, défaut : le namespace de la watch)
      doit avoir le dépôt associé (`PUT /api/namespaces/{id}/git`), les agents `Bug*`, l'intégration `JIRA`, et un
      workstream Factory mappé. Sinon Factory refuse le run au precheck
      (`The namespace '<id>' has no repository associated`).
- [ ] Rien à changer dans `application.yml` : l'enregistrement `factory` a déjà les 5 outils `GIT__git_*`
      et `case-workspaces: true`, l'enregistrement `coday-durable` a déjà les outils `JIRA__*` (Jira REST),
      ATLASSIAN (mode `mcp`) et DATADOG.
- [ ] Si les intégrations du namespace ne s'appellent pas `JIRA` / `DATADOG` (ou `ATLASSIAN` en mode `mcp`) :
      `AGENTOS_APP_CODAY_DURABLE_JIRA_REST=<nom>` (`JIRA`), `AGENTOS_APP_CODAY_DURABLE_JIRA=<nom>` (`ATLASSIAN`)
      et `AGENTOS_APP_CODAY_DURABLE_DATADOG=<nom>`.
- [ ] Intégration Jira REST : `agentos-config/specs/jira-cloud-v3.yaml` copié dans `<configPath>/specs/`,
      `agentos-config/integrations/JIRA.yaml` dans `<configPath>/integrations/` avec `baseUrl` = ton site
      (`https://acme.atlassian.net`). L'intégration doit apparaître avec 7 outils (`GET /api/integration-types`,
      page Connections → Tools, ou la description du namespace).
- [ ] `AGENTOS_OAUTH_REDIRECT_URI` = la page de callback de l'UI AgentOS (`…/agentos/oauth/callback`),
      sinon le bouton Connect ne peut pas lancer l'autorisation.
- [ ] Intégration Datadog = serveur MCP officiel, URL avec `?toolsets=core,dashboards`
      (sinon pas de `get_datadog_dashboard`, donc pas d'« Inspect »).

### Factory

- [ ] `AGENTOS_URL` (si AgentOS n'est pas sur `http://localhost:8124`).
- [ ] `FACTORY_AGENTOS_APP_KEY`.
- [ ] `FACTORY_AGENTOS_APP_USER` = l'utilisateur pour qui Factory agit, **seulement** si AgentOS est en
      mode `auth` et que Factory n'a pas d'appelant à lui.
- [ ] Factory tourne **sur la même machine** qu'AgentOS : il exécute build et tests directement dans le
      dossier du worktree renvoyé par AgentOS.
- [ ] `FACTORY_WORKSPACE_ENABLED` reste à `true` (valeur par défaut).

### Le dépôt à corriger

- [ ] Il déclare `build` et `tests` dans `factory/verification.json`, sinon ces étapes sont refusées
      (`VERIFICATION_NOT_DECLARED`) :
      ```json
      { "schemaVersion": "1", "verifications": {
          "build": { "command": "..." },
          "tests": { "command": "...", "timeoutMs": 900000 } } }
      ```

### L'utilisateur pour qui les apps agissent

- [ ] Droit de lecture sur le namespace et sur les cases des runs Factory.
- [ ] Une connexion GitHub sur l'intégration `GIT` (compte qui pousse et ouvre les PR).
- [ ] Jira (REST) : un Auth Setting `JIRA_BASIC` **par utilisateur** (type `BASIC_AUTH`, scope utilisateur) : email
      Atlassian + [jeton d'API](https://id.atlassian.com/manage-profile/security/api-tokens). Datadog connecté
      **une fois** depuis le cockpit, page **Connections** (bouton Connect, consentement dans la popup ; il faut
      être connecté à l'UI AgentOS dans ce navigateur). AgentOS garde les tokens OAuth et les renouvelle.
      (Mode `mcp` : Atlassian aussi se connecte par la page Connections.)

### Agents AgentOS (yaml dans `durable/agentos-config/agents/`)

- [ ] `BugAnalyst`, `BugFixer`, `BugReviewer` dans le namespace, chacun avec `FACTORY_WORKER`
      (`BugAnalyst` et `BugReviewer` lisent le ticket par `JIRA` avec `[searchIssues, getIssue]`).
- [ ] `Durablay` avec l'intégration `CODAY_DURABLE` (`run_log_sweep` suffit en mode `direct`).
- [ ] Plus besoin de `Gitay` ni de `PrOpener` (supprimé).

### GitHub (watches d'issues et de runs Actions, ALERT seulement)

- [ ] **`GITHUB_TOKEN` externe** : Auth Setting `GITHUB_TOKEN` (`BEARER_TOKEN`) **par utilisateur** dans AgentOS, jeton GitHub
      fine-grained avec Issues: read et Actions: read sur le dépôt (rien à créer côté coday-durable, la page Connections ne le crée pas).
- [ ] `agentos-config/specs/github-readonly.yaml` copié dans `<configPath>/specs/` et `agentos-config/integrations/GITHUB_API.yaml`
      dans `<configPath>/integrations/`, puis la config de l'intégration **rechargée** ; l'intégration doit apparaître avec 13 outils
      de lecture.
- [ ] Le grant de l'app `coday-durable` (`application.yml` d'AgentOS, 7 outils `GITHUB_API__*`) n'est lu qu'au démarrage :
      **redémarrer AgentOS** s'il tournait déjà. Autre nom d'intégration : `AGENTOS_APP_CODAY_DURABLE_GITHUB` (AgentOS) **et**
      `DURABLE_GITHUB_INTEGRATION` (ici).
- [ ] Aucun mode `TICKET` / `FIX` : refusé exprès pour GitHub (le workflow `bug-fix` ne lit qu'un ticket Jira).

### coday-durable

- [ ] `AGENTOS_URL`, `FACTORY_URL` (si pas les valeurs par défaut).
- [ ] `DURABLE_AGENTOS_AGENT_CONFIG_ID` (id de l'agent Durablay).
- [ ] `DURABLE_FACTORY_BEARER_TOKEN` si Factory n'est pas en sécurité `local`.
- [ ] `DURABLE_ACTIONS_EXECUTOR=direct` (valeur par défaut).
- [ ] Jira : `DURABLE_JIRA_SITE_URL` (`https://acme.atlassian.net`, pour les liens des tickets),
      `DURABLE_JIRA_ISSUE_TYPE` (défaut `Bug`). `DURABLE_JIRA_MODE=rest|mcp` (défaut `rest`) ;
      `DURABLE_JIRA_CLOUD_ID` seulement en mode `mcp`.
- [ ] Datadog : rien sans clés API, il passe par AgentOS (connexion du cockpit). `DURABLE_DATADOG_SITE`
      pour les liens (`datadoghq.eu`), `DURABLE_DATADOG_INTEGRATION` si l'intégration ne s'appelle pas
      `DATADOG`. Avec `DURABLE_DATADOG_API_KEY` + `APP_KEY`, l'API REST est utilisée à la place
      (`DURABLE_DATADOG_MODE=api|agentos` pour forcer).
- [ ] Jira : `DURABLE_JIRA_INTEGRATION` si l'intégration ne s'appelle pas `JIRA` (`ATLASSIAN` en mode `mcp`).
- [ ] Slack : `DURABLE_SLACK_BOT_TOKEN` (sans token, les messages sont seulement écrits dans les logs).
- [ ] Juge jev : `DURABLE_JUDGE_PROVIDER=jev`, `DURABLE_JUDGE_BASE_URL`, `DURABLE_JUDGE_API_KEY`,
      `DURABLE_JUDGE_MODEL`. Via Requesty : URL `https://router.requesty.ai/v1/chat/completions`,
      modèle `typesafe/jev-1.14.0`. Sans URL, le tri se fait par règles uniquement.

## 2. Points jamais vérifiés contre le réel

À regarder en premier : ce sont les endroits où un nom ou un format a été supposé.

- [ ] **Jira REST (mode `rest`, défaut)** : les noms et formats sont ceux de l'API Jira Cloud v3 et du plugin
      `HTTP_API` lus dans le code, jamais exécutés en réel. À voir en premier : le chargement du spec et de
      l'intégration, l'authentification Basic avec le `JIRA_BASIC` de l'utilisateur, `createIssue` avec une description
      ADF, la réponse de `searchIssues` (après `keepPaths`), une JQL « non bornée » que `search/jql` pourrait refuser.
- [ ] **Outils Atlassian (mode `mcp` seulement)** : noms et paramètres vérifiés contre le serveur MCP réel
      (`createJiraIssue`, `searchJiraIssuesUsingJql`, `transitionJiraIssue`, `addOrEditJiraIssueComment`, `getJiraIssue`).
      Reste à voir : le tableau `transitions` de `getJiraIssue` avec `expand: "transitions"` (pas d'outil de liste).
      Ils ne sont plus configurables un par un :
      le nom de l'intégration (`DURABLE_JIRA_INTEGRATION`) et la liste `tools` de l'enregistrement `coday-durable`
      côté AgentOS.
- [ ] **Outils Datadog MCP** : paramètres de `search_datadog_logs` / `get_datadog_dashboard` et format
      des réponses supposés (lecture souple : JSON, YAML ou tableau, noms pris dans le schéma). Page
      Connections → Datadog → Tools : voir les schémas, et « Run » pour voir la réponse brute. Si
      Inspect ou un sweep échoue, l'erreur montre le début de la réponse de l'outil.
- [ ] **Réponses jev** : elles sont validées strictement. Une réponse refusée fait retomber sur les
      règles (visible dans le ledger du sweep).
- [ ] **Texte de `GIT__git_status`** : Factory lit « On branch X at SHA », « HEAD is detached at SHA »,
      « The branch matches the last pushed or fetched commit », « No local changes ». Un autre texte
      fait échouer `create-case-branch` (« could not read the worktree status »).
- [ ] **Chemin du worktree** : `GET /api/apps/case-workspaces/{caseId}` doit renvoyer un
      `repositoryPath` que Factory peut lire et où il peut exécuter des commandes.

## 3. Tests, dans l'ordre

Chaque étape isole une brique ; ne passer à la suivante que si elle marche.

0. **Connexions** : cockpit → Connections, saisir le namespace, Connect sur Datadog (et sur Atlassian en mode `mcp`)
   → « Connected ». En mode `rest`, l'intégration `JIRA` y apparaît « Connected » dès que `JIRA_BASIC` existe pour
   l'utilisateur (pas de bouton Connect : un secret statique). Puis Datadog → Tools → Run `search_datadog_logs`
   avec `{"query":"status:error"}`.
1. **Appel d'app Jira, à la main** (REST) : d'abord la connexion, puis un vrai ticket. (Le mode `mcp` se teste de la
   même façon avec `ATLASSIAN__getAccessibleAtlassianResources`.)
   ```
   curl -X POST http://localhost:8124/api/apps/tool-calls \
     -H 'X-AgentOS-App-Name: coday-durable' -H 'Content-Type: application/json' \
     -d '{"namespaceId":"<ns>","toolName":"JIRA__getMyself","payload":{}}'
   curl -X POST http://localhost:8124/api/apps/tool-calls \
     -H 'X-AgentOS-App-Name: coday-durable' -H 'Content-Type: application/json' \
     -d '{"namespaceId":"<ns>","toolName":"JIRA__getTransitions","payload":{"issueIdOrKey":"<CLE-1>"}}'
   ```
   Attendu : `success: true`, `getMyself` rend l'utilisateur du jeton (`accountId`, `displayName`), `getTransitions`
   rend `{transitions:[{id,name,to:{name}}]}`. Sinon : `AUTHORIZATION_REQUIRED` (pas de `JIRA_BASIC` pour cet
   utilisateur), `UNAUTHORIZED` (email ou jeton refusés), `FORBIDDEN`, `HTTP_CLIENT_ERROR` (clé inconnue),
   `TOOL_NOT_AVAILABLE` (intégration `JIRA` absente du namespace ou spec non chargé), 401 (app non reconnue),
   403 (outil non accordé ou pas de droit de lecture sur le namespace).
2. **Worktree d'un case**, sur un case existant du namespace :
   `GET /api/apps/case-workspaces/<caseId>` avec la clé Factory → `equipped`, `status`, `repositoryPath`.
3. **Sweep sans action** : une watch en mode `ALERT` sur un vrai dashboard Datadog, « Sweep now »
   dans le cockpit. Vérifier les sources lues, les incidents, le coût du juge, le message Slack.
4. **Ticket Jira** : passer la watch en mode `TICKET`. Vérifier le ticket (label
   `durable-<empreinte>-<n>`), puis relancer un sweep : **pas** de second ticket.
5. **Workflow bug-fix** : passer en mode `FIX` sur un incident simple et reproductible. Suivre dans
   Factory : `analyse` → `prepare-branch` (branche `factory/<TICKET>`) → `fix` → `build` / `tests`
   (vérifier dans la trace que `cwd` est bien le worktree du case, pas le dépôt par défaut) →
   `review` → `open-pr` (PR **brouillon**) → `human-review`.
6. **Retour dans coday-durable** : au sweep suivant, l'incident passe en IN_REVIEW avec l'URL de la PR
   (lue dans `pullRequest` de `get_workflow`), et le message Slack donne le numéro de PR.
7. **Rejeu** : relancer l'étape `open-pr` → elle doit passer avec « Pull request #N is already open »,
   sans seconde PR.
8. **Cas d'échec** :
   - mettre une mauvaise clé Factory → `build` échoue avec `CODE_WORKTREE_RESOLUTION_FAILED`, rien ne
     s'exécute ;
   - casser un test du dépôt → `tests` échoue, `review` et `open-pr` sont bloquées.
9. **GitHub, issues** (`GITHUB_ISSUES`, mode ALERT, `#canal` de test) : cockpit → Connections : l'intégration GitHub apparaît et son
   Tools → Run `searchIssues` avec `{"q":"repo:<o>/<r> is:issue is:open"}` répond. Nouvelle watch, coller
   `https://github.com/<o>/<r>/issues?q=is%3Aopen+label%3Abug` : type « GitHub issues » détecté, Inspect donne le nombre d'issues.
   « Sweep now » : tout est `BASELINE`, aucun message. Créer une issue incomplète : un message Slack « incomplet : manque … » **une
   fois** ; la compléter : au sweep suivant un message « complète, prête » ; **aucun** commentaire ni ticket côté Jira, aucun run
   Factory. Relancer un sweep sans changement : aucun nouveau message.
10. **GitHub, builds** (`GITHUB_ACTIONS`) : coller `https://github.com/<o>/<r>/actions/workflows/ci.yml?query=branch%3Amain`, renseigner
    les filtres. Lancer un run, faire un premier sweep **pendant** qu'il tourne, puis le faire échouer : au sweep suivant un message
    « failed » avec le lien du run et le job en échec, **une seule fois** même après un redémarrage de coday-durable et plusieurs
    sweeps. Relancer le run (rerun) : un nouveau message « attempt 2 ». Un run annulé ou seulement en cours : rien.
11. **Cas d'échec GitHub** : retirer le `GITHUB_TOKEN` → Inspect / sweep échouent avec un message qui nomme le jeton, rien n'est
    marqué « gone » ni perdu. Supprimer un run vu en cours : le sweep échoue (404 ambigu : run supprimé ou accès perdu), l'item garde
    son état ; le passer en Muted dans le cockpit arrête le suivi. Demander `mode: FIX` par l'API sur une watch GitHub : 400.

12. **Analyse d'un échec Factory** (`FACTORY_RUNS`, `failureResponse`, jamais exécutée en réel, ni compilée ni testée : seule une relecture statique a eu lieu).
    Activation volontaire : sans `actions.failureAnalysis`, la watch reste `ALERT_ONLY` (message d'échec simple, aucun case, aucun appel Jira). La watch reste en mode `ALERT`.
    Les délais ci-dessous sont des **minimums observés au sweep suivant** : le service n'a pas de minuterie, tout avance à chaque sweep de la watch
    (`schedule.everyMinutes`, 15 par défaut) ; la synthèse arrive entre 1 et 2 intervalles après l'échec, plus la durée de l'architecte. Pour tester vite,
    mettre l'intervalle à 5 minutes et utiliser « Sweep now » (un sweep par créneau).
    - [ ] Réglages du service (variables, défauts) : `DURABLE_DIAGNOSIS_ARCHITECT_AGENT` (vide), `_MAX_STARTS_PER_SWEEP` (2), `_MAX_IN_FLIGHT` (3),
          `_MAX_PER_DAY` (20), `_TIMEOUT_MINUTES` (30), `_MAX_START_ATTEMPTS` (3), `_MESSAGE_SETTLE_MINUTES` (2), `_MAX_TICKET_ATTEMPTS` (3),
          `_TICKET_GRACE_MINUTES` (5), `_MAX_EVIDENCE_WORKFLOWS` (3). Pour `DIAGNOSE_AND_TICKET` : `DURABLE_JIRA_SITE_URL` (lien du ticket dans Slack) et le
          `JIRA_BASIC` du propriétaire de la watch (aucune nouvelle autorisation d'app : `JIRA__searchIssues` / `createIssue` sont déjà accordés).
    - [ ] Agent `Architect` (`agentos-config/agents/Architect.yaml`) copié dans `<configPath>/agents/` du namespace **de la watch** (ou créé et déployé), le
          modèle `BIG` existant dans ce namespace ; aucun autre agent dont le nom commence par `Architect`. Le propriétaire de la watch peut le lire.
    - [ ] **Avant toute watch** : lire la définition résolue de l'agent (`GET /api/agent-configs/{id}/definition?namespaceId=<ns>`, liste `tools`). Elle ne doit
          montrer aucun outil d'écriture ni `QUERY_USER__queryUser`, `case-exchange__*`, `namespace-exchange__*`. Sinon ajouter `<NOM>: []` au fichier pour chaque
          intégration `autoGrant` du déploiement. durable ne peut pas vérifier que l'agent nommé est sans outil : il ne contrôle que son nom (activé, exact,
          pas préfixe d'un autre) et l'agent réellement sélectionné par AgentOS.
    - [ ] `GET /api/agent-configs/by-parentId/<ns>` rend `name` et `enabled` ; aucun autre agent dont le nom commence par `Architect`.
    - [ ] Watch en `DIAGNOSE` sans agent ni défaut de service : refusée au démarrage (`architectAgent`). `DIAGNOSE_AND_TICKET` sans `jiraProjectKey` : refusée aussi.
    - [ ] Watch en `DIAGNOSE`, un workflow Factory qui échoue : un case AgentOS apparaît (titre « Failure analysis … »), un seul message
          `@Architect [durable-failure-analysis:<id>] …` ; dans `GET /api/case-events/by-parentId/<case>` : un `AgentSelectedEvent` avec
          `agentName`, des `CaseStatusEvent` RUNNING puis IDLE, un `MessageEvent` d'acteur `AGENT` en JSON.
    - [ ] Un seul message Slack de synthèse (verdict, cause « hypothèse » ou « établie », preuves `E1…`), rien dans Jira. Relancer des sweeps et redémarrer le service :
          ni second case, ni second message, ni second résumé (pas de promesse « exactement une fois » : au pire la synthèse part deux fois après un crash).
    - [ ] `DIAGNOSE_AND_TICKET` sur un échec technique : un seul ticket (labels `coday-durable`, `durable-failure-analysis`, `durable-diag-…`) ;
          échec non technique ou incertain : aucun ticket. Couper Jira (jeton invalide) : synthèse « No Jira ticket » après 3 essais.
    - [ ] Couper AgentOS pendant l'envoi : aucune seconde question ; après `message-settle-minutes` (au sweep suivant) le marqueur est cherché ; s'il manque,
          « could not be confirmed … not sent again ». Un agent qui pose une question au lieu de répondre : analyse « unavailable », jamais de ticket.
    - [ ] Index Jira en retard (créer puis chercher le label tout de suite) : jamais de second ticket ; un create dont la réponse est perdue donne « may or may not exist »
          avec le label à rapprocher à la main ; régler `ticket-search-grace-minutes`.
    - [ ] Limites : `_MAX_PER_DAY=1` avec deux échecs : le second est annoncé « queued » une fois, puis analysé le lendemain (UTC), y compris après un redémarrage.
    - [ ] `ALERT_ONLY` et une attente humaine : message simple inchangé, aucun case, aucun appel Jira.
    - [ ] Aucune écriture dans Factory (ni start, ni retry, ni answer, ni cancel) pendant tout cela.

## 4. Rappels

- Jamais de merge automatique : la PR reste un brouillon, un humain relit et merge.
- Ne jamais pousser sur `origin` (whoz-oss/coday) : seulement sur `backup` (Benji147/my_coday).
- Détails de conception : `durable/README.md` et `agentos/docs/app-tool-calls.md`.
