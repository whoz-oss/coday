# coday-durable : suivi de l'activité et goulots d'étranglement

Statut : **lots 1 à 4 codés** (fiches de run, suivi des PR dans GitHub, routes `/api/durable/activity/*`, page « Activity » du
cockpit, accès en lecture seule, vue goulots, encours, envoi hebdomadaire), plus l'entonnoir (§ 6.1), la qualité (§ 6.3) et la
répartition du coût (§ 6.4). Le récapitulatif n'est envoyé qu'une fois un canal
Slack configuré. Décisions en § 11.

## 1. Objectif

Savoir **où la chaîne perd du temps, de l'argent ou des items**, pour décider quoi améliorer ensuite. Deux lecteurs :

| Lecteur | Question | Ce qu'il lui faut |
|---|---|---|
| **Pilote** (le tech lead qui fait tourner la chaîne) | « Pourquoi ce run a échoué, quelle étape traîne, quelle cause revient ? » | le détail, jusqu'à l'item, avec des liens |
| **Direction** | « Ça marche ? Ça coûte combien ? Où faut-il investir ? » | une synthèse par semaine, des tendances, les 3 goulots du moment |

Les mêmes chiffres servent aux deux : la vue direction est un résumé de la vue pilote, jamais un calcul à part.

### Ce que ce n'est pas

- Pas une mesure de la productivité des personnes : on mesure la **chaîne**, pas qui relit vite ou lentement. Les
  temps d'attente humaine sont agrégés par étape, jamais affichés par personne.
- Pas un outil de BI : une page du cockpit, un récapitulatif Slack, un export CSV. Pas de Grafana, pas de librairie
  de graphiques (SVG fait main, comme le reste du cockpit).
- Pas de temps réel : les chiffres sont figés à la fin de chaque run (§ 4).

## 2. La chaîne mesurée

```
 Source ──▶ Tri ──▶ Ticket ──▶ Prêt ──▶ Run Factory ──▶ PR ouverte ──▶ PR mergée ──▶ Déployé / résolu
(Datadog,  (juge)  (Jira)   (readiness)  (agents)       (GitHub)      (relecture)
 Jira,
 GitHub,
 Slack)
```

Pour chaque étape on veut trois choses :

1. **Combien passent** (débit) et **combien décrochent** (entonnoir) ;
2. **Combien de temps on y reste** (médiane et 90ᵉ centile : la moyenne cache les items bloqués des jours) ;
3. **Combien attendent en ce moment** (encours) : une étape où l'encours grossit semaine après semaine est un goulot.

**Le goulot, c'est l'étape où les items passent le plus de temps à attendre**, pas celle où ils travaillent le plus.
On sépare donc toujours, dans un run, le temps où un agent travaille et le temps où il attend un humain.

## 3. Ce qui est déjà enregistré

| Donnée | Où | Remarque |
|---|---|---|
| Historique daté de chaque item (`DETECTED` → `TICKETED` → `FIXING` → `IN_REVIEW` → `RESOLVED`, `FAILED`, `MUTED`) | `WorkItem.history` | toutes les durées entre étapes s'en déduisent |
| Source, catégorie (code / infra / tiers / bruit), criticité | `WorkItem` | découpage des chiffres |
| Ticket, run, PR | `jiraKey`, `workflowId`, `pullRequestUrl` | liens vers le détail |
| Régressions | `WorkItem.reopenCount` | item revenu après résolution |
| Causes d'échec par tentative | `RunSequencingState.failedAttempts` | depuis le patch des garde-fous du superviseur |
| Coût du juge, appel par appel | `JudgeCall` (tokens, USD, modèle) ; total par balayage dans `SweepCost` | |
| Actions de chaque balayage | `Sweep.actions` (ticket créé, run lancé, transition) | |
| Coût réel d'un run | Factory `GET /workflows/{id}/metrics` → `realCost` (USD, tokens, cache, détail par case) | lu run par run |
| Durées d'une tentative d'agent | Factory, tentatives : `activeDurationMs`, `waitingDurationMs`, `startedAt`, `completedAt`, `failureCode` | durable ne lit aujourd'hui que `status`, `failureCode`, `waitingSince` (`FactoryAttempt`) : mapping à étendre |
| Relances, interactions humaines | Factory `/retries`, interactions | |

**Attention :** `GET /workflows/{id}/timing` de Factory renvoie `activeMs` et `waitingHumanMs` **à 0 en dur**. On ne
s'en sert pas : les durées sont additionnées à partir des tentatives.

## 4. Ce qui manque

1. **Le devenir des PR** (fait, lot 2). `getPullRequest` (keepPaths complétés : `closed_at`, `commits`, `additions`,
   `deletions`, `user.type`), plus `listPullRequestReviews` et `listPullRequestCommits` ajoutés à la spec. Une relecture ou
   un commit ne compte que s'il vient d'une personne : ni l'auteur de la PR (l'identité de l'agent), ni un bot.
   **Limite :** si Factory ouvre les PR avec le token d'une personne, les commits de cette personne ne sont pas vus comme
   des retouches humaines.
2. **Une fiche figée par run** (§ 5) : Factory répond run par run et peut purger ses données ; rien n'additionne sur
   une semaine.
3. **Le coût du superviseur** (son case AgentOS), lu comme celui d'un run, par semaine.

## 5. La fiche de run (`RunRecord`)

Quand un run Factory suivi par durable **se termine** (PR ouverte, échec, annulation), durable lit une fois Factory et
enregistre une fiche dans Neo4j. Quand la PR **se ferme** (mergée ou abandonnée), il complète la fiche avec GitHub.
Ensuite la fiche ne bouge plus.

```
RunRecord
  workflowId, workflowType, namespace, workstream
  itemId, watchId, source (DATADOG_LOGS / JIRA / GITHUB_ISSUES / SLACK_CHANNEL...), category, critical
  jiraKey, attempt (reopenCount + 1)
  -- temps de l'item avant le run (depuis WorkItem.history)
  detectedAt, ticketedAt, readyAt, runStartedAt
  -- le run (depuis les tentatives Factory)
  runEndedAt, outcome (PR | FAILED | CANCELLED)
  agentActiveMs, humanWaitMs, humanQuestions, retries
  failureCode, failureCause (normalisée, celle de failedAttempts)
  costUsd, tokensIn, tokensOut, tokensCached, unknownCostCount
  -- la PR (depuis GitHub, complétée à sa fermeture)
  prOpenedAt, firstReviewAt, reviewRounds, prClosedAt, merged
  humanCommits (commits d'un humain après l'agent), additions, deletions, changedFiles
  -- qualité de la fiche
  complete: Boolean, missing: [ "cost", "attempts", "github" ... ]
```

- **Honnêteté** : une valeur que durable n'a pas pu lire est **absente et listée dans `missing`**, jamais mise à 0. La
  page dit « coût connu pour 42 runs sur 45 ». Même principe que le reste de durable (jamais de trou silencieux).
- **Runs lancés hors de durable** : la surveillance des exécutions Factory (portée `ALL`) les voit aussi ; ils ont une
  fiche sans la partie « avant le run » (pas de source ni de ticket connus). On voit ainsi toute l'activité Factory,
  pas seulement celle que durable a lancée.
- **Reprise** : une fiche est écrite une seule fois par `workflowId` (clé unique). Les runs passés peuvent être
  rattrapés une fois au démarrage, à partir des items existants et des runs que Factory a encore.

## 6. Les indicateurs

### 6.1 Entonnoir : où les items décrochent

```
Détectés 120 ─▶ Gardés par le tri 64 ─▶ Ticket 58 ─▶ Prêts 41 ─▶ Run lancé 39 ─▶ PR 30 ─▶ Mergées 24
                (56 bruit / infra)                  (17 incomplets)           (9 échecs)  (6 abandonnées)
```

Par semaine, filtrable par source, watch, workstream, catégorie. Chaque perte a sa raison, cliquable jusqu'aux
items.

### 6.2 Temps par étape : où ça attend

| Étape | Médiane | 90ᵉ centile | Encours | Tendance |
|---|---|---|---|---|
| Détection → ticket | 14 min | 40 min | 2 | = |
| Ticket → prêt | 1,5 j | 6 j | 17 | ↑ |
| Prêt → run lancé | 20 min | 3 h | 1 | = |
| Run : agent au travail | 38 min | 1 h 50 | 3 | = |
| Run : **attente d'un humain** | 2 h | 1 j | 4 | ↑ |
| PR ouverte → première relecture | 9 h | 3 j | 6 | ↑ |
| Première relecture → merge | 4 h | 2 j | 4 | = |

Les valeurs ci-dessus sont un **exemple de lecture** : ici le goulot est en amont (tickets pas prêts) et à la
relecture, pas chez les agents. C'est exactement le genre de conclusion que la page doit rendre évidente.

**Délai de bout en bout** (détection → PR mergée), médiane et 90ᵉ centile, par semaine : l'indicateur unique pour la
direction.

### 6.3 Qualité : ce qui revient

- Runs réussis **du premier coup** / après relance / jamais.
- **Causes d'échec** classées par fréquence (les 5 premières), avec le nombre de runs et le coût perdu de chacune.
  Une cause qui revient est une amélioration à faire dans les agents, les skills ou le workflow.
- PR **mergées sans retouche** humaine / retouchées / abandonnées.
- Tours de relecture par PR (médiane).
- **Régressions** : items revenus après résolution (`reopenCount`).
- Part de **bruit** écartée par le tri (et, avec la source Slack, les corrections de tri des humains).

### 6.4 Coût

- Coût par run, **coût par PR mergée** (coût total de la semaine, échecs compris, divisé par les PR mergées : un run
  raté coûte aussi).
- Répartition : runs Factory / juge / superviseur.
- Coût perdu dans les runs échoués, par cause (§ 6.3).

### 6.5 Les humains (agrégés, jamais par personne)

- Nombre de questions posées par les agents et le superviseur, par étape et par type.
- Temps d'attente cumulé par étape.
- Ce chiffre montre **où la chaîne dépend des humains**, pas qui répond lentement.

### 6.6 Ce qui est codé pour 6.1, 6.3 et 6.4

- **Entonnoir** : les items **détectés pendant la période** (date de création), sources de surveillance exclues (exécutions
  Factory, GitHub Actions : ce ne sont pas des livraisons), baseline exclue. Étapes : détecté → gardé par le tri → ticket →
  run lancé → PR → mergée. Pour chaque étape, les pertes avec leur raison (bruit / infra / tiers, mis en sourdine, watch en
  alerte seule, ticket incomplet, watch pas en FIX, run échoué, PR fermée sans merge...) et, à part, ceux **encore en
  route** : un ticket qui attend son run n'est pas perdu. Pas encore de filtres par source / watch dans la page.
- **Qualité** : par item lancé par durable ayant un run sur la période, PR du premier coup / après une relance / échecs
  seulement ; items revenus après résolution ; demandes de changement par PR mergée (médiane). « Mergée sans retouche
  humaine » était déjà là (lot 2).
- **Coût** : runs Factory (dont runs échoués), juge (lu dans son registre d'appels). Le **superviseur n'est pas mesuré**
  par durable (son agent tourne dans AgentOS) : affiché « not measured », jamais zéro.

## 7. La vue « goulots »

En tête de page, calculée en code, **3 constats au plus**, chacun avec son chiffre et un lien vers les items :

- l'étape dont le 90ᵉ centile ou l'encours a le plus augmenté sur 4 semaines ;
- la cause d'échec qui a coûté le plus (runs × coût) sur 4 semaines ;
- l'étape où l'attente humaine pèse le plus dans le délai de bout en bout.

Règles fixes, pas de modèle : le même chiffre donne toujours le même constat. Un constat n'est affiché que s'il porte
sur assez d'items (ex. au moins 5 sur la période) ; sinon « pas assez de données ».

**Ce qui est codé (lot 4)** — `ActivityService.bottlenecks`, route `GET /api/durable/activity/bottlenecks` :

- fenêtre : les 28 derniers jours, comparés aux 28 d'avant ;
- **étape qui ralentit** : parmi les étapes avec au moins 5 runs dans les deux fenêtres, celle dont le 90ᵉ centile a le
  plus augmenté, si la hausse dépasse 25 % et 10 min. L'**encours** n'entre pas dans cette règle : durable ne garde pas
  d'historique de l'encours, seulement sa valeur actuelle ;
- **échec coûteux** : la cause revenue au moins 2 fois (regroupement `sameCause`) qui a coûté le plus, puis la plus fréquente ;
- **attente humaine** : parmi les étapes qui attendent des personnes (ticket → run, attente pendant le run, PR → première
  relecture, relecture → merge) avec au moins 5 runs, celle qui cumule le plus de temps, en part du temps mesuré sur
  toutes les étapes (pas du délai de bout en bout, rarement connu : il faut un run lancé par durable et mergé).

**Encours** (`StageStat.wip`, valeur actuelle) : tickets des watches FIX qui attendent leur run, PR des runs des 90
derniers jours encore ouvertes sans relecture / relues. Les autres étapes n'ont pas d'encours (null, pas zéro).

**Envoi hebdomadaire** : opération `send_activity_digest` (`POST /api/durable/agent/activity-digest`) appelée par un
ScheduledPrompt hebdomadaire sur l'agent LOOP Durablay (message
`{"search":{"tool":"CODAY_DURABLE__send_activity_digest","params":{}}}`), sans LLM. Elle envoie le récapitulatif de la
dernière semaine complète, une seule fois par semaine (marque en base), et répond `sent = false` avec la raison tant
qu'aucun canal n'est configuré : le planning peut être posé avant Slack. Le récapitulatif reprend le premier constat
« étape » de la vue goulots.

## 8. Où on le lit

1. **Cockpit, page « Activity »** : vue goulots, entonnoir, tableau des étapes, qualité, coût. Période (semaine, 4
   semaines, trimestre), filtres, et chaque chiffre cliquable jusqu'aux items et aux runs. Interface en anglais
   (dates en-GB), comme le reste du cockpit.
2. **Récapitulatif hebdomadaire Slack**, le lundi matin, dans le canal choisi : 5 lignes, avec les tendances.
   ```
   Week 51 · 24 PRs merged (↑ 4) · end-to-end median 2.1 d (↓) · cost per merged PR $3.10 (=)
   Top bottleneck: ticket → ready, 17 tickets waiting (↑ 6), p90 6 d
   Top failure cause: "Gradle test failed" · 5 runs · $14 lost
   ```
   C'est le format destiné à la direction : il se lit sans ouvrir le cockpit.
3. **Export CSV** des fiches de run, pour un tableur ou une présentation.

## 9. Implémentation

| Lot | Contenu | Écrit quelque part ? |
|---|---|---|
| 1 | Étendre `FactoryAttempt` (durées, dates) et lire `/metrics` ; `RunRecord` + écriture à la fin d'un run ; rattrapage des runs passés | Neo4j de durable seulement |
| 2 | Spec GitHub (`listPullRequestReviews`, `listPullRequestCommits`), complétion des fiches à la fermeture de la PR | Neo4j de durable seulement |
| 3 | Page « Activity » : entonnoir, tableau des étapes, qualité, coût, export CSV | rien |
| 4 | Vue goulots (§ 7) et récapitulatif hebdomadaire Slack | un message Slack par semaine |

Les lots 1 et 2 commencent à remplir les fiches tout de suite : plus ils démarrent tôt, plus l'historique sera long
quand la page arrivera.

Calculs : faits à la lecture de la page, sur les fiches de la période (quelques centaines par mois : pas besoin de
pré-agréger). Si le volume grossit, un agrégat par semaine pourra être ajouté sans changer les fiches.

## 10. Limites connues

- Les durées « avant le run » viennent de durable : un ticket créé à la main dans Jira n'a pas de date de détection,
  seulement sa date de création Jira.
- « Retouche humaine » se base sur l'auteur des commits : un humain qui pousse avec l'identité du bot n'est pas vu.
- Le coût AgentOS peut être inconnu pour certains modèles (`unknownCostCount`) : il est signalé, pas estimé.
- Les runs que Factory a déjà purgés au moment du rattrapage n'ont pas de fiche.

## 11. Décisions

Prises le 2026-12-19 :

1. **Périmètre : toute l'activité Factory** (portée `ALL` de la surveillance des exécutions), pas seulement les runs
   lancés par durable. Les runs lancés ailleurs ont une fiche sans la partie « avant le run » (§ 5).
2. **La direction a accès au cockpit.** Conséquence : il faut un accès **en lecture seule** à la page « Activity »
   (aujourd'hui le cockpit est en loopback ou derrière le proxy avec `DURABLE_API_TOKEN`, qui ouvre tout). Fait au
   lot 3 : `durable.security.viewers` (`DURABLE_VIEWERS`) liste les identités lectrices, lues dans l'en-tête que pose
   le proxy de Coday (`X-External-User-Id`, ou `x-forwarded-email`) ; un lecteur n'a que les `GET` de
   `/api/durable/activity` et `/api/durable/me`, tout le reste répond 403 (ni balayage, ni watch, ni superviseur, ni
   envoi du récapitulatif). Le cockpit ne lui montre que la page « Activity ». Une identité absente de la liste garde
   l'accès complet : la liste restreint, elle n'ouvre rien de plus que le proxy.
3. **Pas de cibles pour l'instant** : on observe et on accumule les fiches. Les tendances sont affichées sans
   couleur « bon / mauvais ». Des cibles pourront être ajoutées plus tard sans changer les fiches.
4. **Pas de comparaison temps humain / coût des agents.** Le temps humain reste affiché en heures, agrégé par étape
   (§ 6.5), sans valorisation.

Reste ouvert :

- **Récapitulatif hebdomadaire** : quel canal Slack, quel jour. Pas bloquant avant le lot 4.
