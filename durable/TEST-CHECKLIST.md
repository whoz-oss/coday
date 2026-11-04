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
- [ ] Rien à changer dans `application.yml` : l'enregistrement `factory` a déjà les 5 outils `GIT__git_*`
      et `case-workspaces: true`, l'enregistrement `coday-durable` a déjà les outils ATLASSIAN et DATADOG.
- [ ] Si les intégrations du namespace ne s'appellent pas `ATLASSIAN` / `DATADOG` :
      `AGENTOS_APP_CODAY_DURABLE_JIRA=<nom>` et `AGENTOS_APP_CODAY_DURABLE_DATADOG=<nom>`.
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
- [ ] Atlassian et Datadog connectés **une fois** depuis le cockpit, page **Connections** (bouton
      Connect, consentement dans la popup ; il faut être connecté à l'UI AgentOS dans ce navigateur).
      AgentOS garde les tokens et les renouvelle. Un chat agent du namespace marche aussi.

### Agents AgentOS (yaml dans `durable/agentos-config/agents/`)

- [ ] `BugAnalyst`, `BugFixer`, `BugReviewer` dans le namespace, chacun avec `FACTORY_WORKER`.
- [ ] `Durablay` avec l'intégration `CODAY_DURABLE` (`run_log_sweep` suffit en mode `direct`).
- [ ] Plus besoin de `Gitay` ni de `PrOpener` (supprimé).

### coday-durable

- [ ] `AGENTOS_URL`, `FACTORY_URL` (si pas les valeurs par défaut).
- [ ] `DURABLE_AGENTOS_AGENT_CONFIG_ID` (id de l'agent Durablay).
- [ ] `DURABLE_FACTORY_BEARER_TOKEN` si Factory n'est pas en sécurité `local`.
- [ ] `DURABLE_ACTIONS_EXECUTOR=direct` (valeur par défaut).
- [ ] Jira : `DURABLE_JIRA_CLOUD_ID` (cloud id ou `acme.atlassian.net`), `DURABLE_JIRA_ISSUE_TYPE` (défaut `Bug`).
- [ ] Datadog : rien sans clés API, il passe par AgentOS (connexion du cockpit). `DURABLE_DATADOG_SITE`
      pour les liens (`datadoghq.eu`), `DURABLE_DATADOG_INTEGRATION` si l'intégration ne s'appelle pas
      `DATADOG`. Avec `DURABLE_DATADOG_API_KEY` + `APP_KEY`, l'API REST est utilisée à la place
      (`DURABLE_DATADOG_MODE=api|agentos` pour forcer).
- [ ] Jira : `DURABLE_JIRA_INTEGRATION` si l'intégration ne s'appelle pas `ATLASSIAN`.
- [ ] Slack : `DURABLE_SLACK_BOT_TOKEN` (sans token, les messages sont seulement écrits dans les logs).
- [ ] Juge jev : `DURABLE_JUDGE_PROVIDER=jev`, `DURABLE_JUDGE_BASE_URL`, `DURABLE_JUDGE_API_KEY`,
      `DURABLE_JUDGE_MODEL`. Via Requesty : URL `https://router.requesty.ai/v1/chat/completions`,
      modèle `typesafe/jev-1.14.0`. Sans URL, le tri se fait par règles uniquement.

## 2. Points jamais vérifiés contre le réel

À regarder en premier : ce sont les endroits où un nom ou un format a été supposé.

- [ ] **Outils Atlassian** : `ATLASSIAN__createJiraIssue`, `ATLASSIAN__searchJiraIssuesUsingJql`,
      les champs `cloudId` et `additional_fields.labels`. Si le serveur MCP les nomme autrement :
      `durable.jira.create-tool` / `durable.jira.search-tool` côté durable **et** la liste `tools` de
      l'enregistrement `coday-durable` côté AgentOS.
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

0. **Connexions** : cockpit → Connections, saisir le namespace, Connect sur Jira puis Datadog → les deux
   « Connected ». Puis Datadog → Tools → Run `search_datadog_logs` avec `{"query":"status:error"}`.
1. **Appel d'app Jira, à la main.**
   ```
   curl -X POST http://localhost:8124/api/apps/tool-calls \
     -H 'X-AgentOS-App-Name: coday-durable' -H 'Content-Type: application/json' \
     -d '{"namespaceId":"<ns>","toolName":"ATLASSIAN__getAccessibleAtlassianResources","payload":{}}'
   ```
   Attendu : `success: true`. Sinon : `AUTHORIZATION_REQUIRED` (Connect dans le cockpit),
   401 (app non reconnue), 403 (outil non accordé ou pas de droit de lecture sur le namespace).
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

## 4. Rappels

- Jamais de merge automatique : la PR reste un brouillon, un humain relit et merge.
- Ne jamais pousser sur `origin` (whoz-oss/coday) : seulement sur `backup` (Benji147/my_coday).
- Détails de conception : `durable/README.md` et `agentos/docs/app-tool-calls.md`.
