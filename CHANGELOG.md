## 3.56.0 (2026-12-16)

### 🚀 Features

- wz-36305 - better prompting for scheduler config generation ([fbf23f574](https://github.com/whoz-oss/coday/commit/fbf23f574))
- wz-36305 - better prompting for scheduler config generation ([#2215](https://github.com/whoz-oss/coday/pull/2215))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.55.0 (2026-12-15)

### 🚀 Features

- #2052 agent loop search follows pagination ([#2052](https://github.com/whoz-oss/coday/issues/2052))
- wz-35376 - better logs ([7fd0a1e0f](https://github.com/whoz-oss/coday/commit/7fd0a1e0f))
- #2052 agent loop search follows pagination ([#2067](https://github.com/whoz-oss/coday/pull/2067), [#2052](https://github.com/whoz-oss/coday/issues/2052))

### 🩹 Fixes

- #2052 address review: dedupe entities, report search stop reason ([#2052](https://github.com/whoz-oss/coday/issues/2052))
- #2052 address review: keep pages on later page failure, fix limits indent, trim SearchStep ([#2052](https://github.com/whoz-oss/coday/issues/2052))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.54.0 (2026-12-15)

### 🚀 Features

- **agentos-service:** distribute AgentLoop tool execution ([#1818](https://github.com/whoz-oss/coday/pull/1818))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz
- vincent-audibert-whoz

## 3.53.0 (2026-12-14)

### 🚀 Features

- **agentos-service:** create chat bridge endpoint #36494 ([#2151](https://github.com/whoz-oss/coday/pull/2151), [#36494](https://github.com/whoz-oss/coday/issues/36494))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.52.0 (2026-12-02)

### 🚀 Features

- **agentos:** add user fetch pagination (WZ-35739) ([8d4a90b47](https://github.com/whoz-oss/coday/commit/8d4a90b47))
- **agentos:** add paged user and group-member lists with count endpoints (WZ-35739) ([076a18363](https://github.com/whoz-oss/coday/commit/076a18363))
- **agentos:** fix neo4j request and add text index on email (WZ-35739) ([076e8dc0b](https://github.com/whoz-oss/coday/commit/076e8dc0b))
- **agentos:** externalid index and improved query (WZ-35739) ([7ee0daf62](https://github.com/whoz-oss/coday/commit/7ee0daf62))
- **agentos:** improve index names to avoid potential clashes (WZ-35739) ([e139a3bd0](https://github.com/whoz-oss/coday/commit/e139a3bd0))
- **agentos:** add data driven tests (WZ-35739) ([7f1c368df](https://github.com/whoz-oss/coday/commit/7f1c368df))
- **agentos:** add user fetch pagination (WZ-35739) ([#1708](https://github.com/whoz-oss/coday/pull/1708))

### ❤️ Thank You

- Tim Crellin
- tim-crellin-whoz

## 3.51.0 (2026-11-20)

### 🚀 Features

- wz-36265 - increase limit of cases run by agent loop to 100 ([b7238bcea](https://github.com/whoz-oss/coday/commit/b7238bcea))
- wz-36265 - increase limit of cases run by agent loop to 100 ([#1707](https://github.com/whoz-oss/coday/pull/1707))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.50.0 (2026-11-20)

### 🚀 Features

- #WZ-36230 write scheduled prompt in the recipient's voice, using resolveTargets as a hint ([c3089a01a](https://github.com/whoz-oss/coday/commit/c3089a01a))
- wz-36256 - unit test fix ([c832ae1c1](https://github.com/whoz-oss/coday/commit/c832ae1c1))
- #WZ-36256 write scheduled prompt in the recipient's voice, using resolveTargets as a hint ([#1703](https://github.com/whoz-oss/coday/pull/1703))

### 🩹 Fixes

- #WZ-36230 restore resolveTargets as the recipient hint, keeping the neutral examples ([f618ae774](https://github.com/whoz-oss/coday/commit/f618ae774))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.49.0 (2026-11-19)

### 🚀 Features

- wz-35375 - introduce configuration presets ([d129452ed](https://github.com/whoz-oss/coday/commit/d129452ed))
- wz-35375 - regenerate clients and open api ([70a9bc7f0](https://github.com/whoz-oss/coday/commit/70a9bc7f0))
- wz-35375 - add missing frontend file ([98fa41d8f](https://github.com/whoz-oss/coday/commit/98fa41d8f))
- wz-35375 - introduce flow configuration presets in scheduled prompt generation ([#1681](https://github.com/whoz-oss/coday/pull/1681))

### 🩹 Fixes

- wz-35375 - address review of configuration presets ([2aeba37cf](https://github.com/whoz-oss/coday/commit/2aeba37cf))
- wz-35375 - give the loop agent's system prompt to the preset choice ([b76899956](https://github.com/whoz-oss/coday/commit/b76899956))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.48.1 (2026-11-18)

### 🩹 Fixes

- any namespace writer can generate a scheduled prompt config (WZ-35375) ([8222984a8](https://github.com/whoz-oss/coday/commit/8222984a8))
- any namespace writer can generate a scheduled prompt config (WZ-… ([#1679](https://github.com/whoz-oss/coday/pull/1679))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.48.0 (2026-11-18)

### 🚀 Features

- **agentos-service:** #35375 improve LoopConfigGenerationService ([#1678](https://github.com/whoz-oss/coday/pull/1678), [#35375](https://github.com/whoz-oss/coday/issues/35375))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.47.0 (2026-11-17)

### 🚀 Features

- wz-35375 - add generate endpoint to SDK ([1c46000b6](https://github.com/whoz-oss/coday/commit/1c46000b6))
- wz-35375 - add generate endpoint to SDK ([06514ff2f](https://github.com/whoz-oss/coday/commit/06514ff2f))
- wz-35375 - add generate endpoint to SDK ([#1675](https://github.com/whoz-oss/coday/pull/1675))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.46.0 (2026-11-17)

### 🚀 Features

- wz-35375 - LLM loop config generation ([e1bc4781b](https://github.com/whoz-oss/coday/commit/e1bc4781b))
- #35375 POST /api/scheduled-prompts/generate proposes a full scheduled loop from a description ([#35375](https://github.com/whoz-oss/coday/issues/35375))
- wz-35375 - open api ([7bc1a6ca8](https://github.com/whoz-oss/coday/commit/7bc1a6ca8))
- wz-35375 - generate api client ([826b3818e](https://github.com/whoz-oss/coday/commit/826b3818e))
- wz-35375 - generate api client ([c710c8887](https://github.com/whoz-oss/coday/commit/c710c8887))
- wz-35375 - generate api doc and client ([798d7fb58](https://github.com/whoz-oss/coday/commit/798d7fb58))
- #35375 end-user summary of the generated scheduled prompt ([#35375](https://github.com/whoz-oss/coday/issues/35375))
- wz-35375 - generate api doc and client ([f053208be](https://github.com/whoz-oss/coday/commit/f053208be))
- wz-35375 - log prompt to select tools ([3043eae71](https://github.com/whoz-oss/coday/commit/3043eae71))
- #35375 baseFlowConfiguration, a configuration the generation only enriches ([#35375](https://github.com/whoz-oss/coday/issues/35375))
- wz-35375 - generate api doc and client ([a067e8ab0](https://github.com/whoz-oss/coday/commit/a067e8ab0))
- wz-35375 - fix unit test ([f1f4ce437](https://github.com/whoz-oss/coday/commit/f1f4ce437))
- #35375 base arrays are combined with the generated values ([#35375](https://github.com/whoz-oss/coday/issues/35375))
- wz-35375 - fix unit test ([cf6ca94d3](https://github.com/whoz-oss/coday/commit/cf6ca94d3))
- #35375 LLM generation of scheduled loop configurations ([#1665](https://github.com/whoz-oss/coday/pull/1665), [#35375](https://github.com/whoz-oss/coday/issues/35375))

### 🩹 Fixes

- #35375 address review of PR 1665 on search tool selection ([#35375](https://github.com/whoz-oss/coday/issues/35375))
- #35375 address second review of PR 1665 ([#35375](https://github.com/whoz-oss/coday/issues/35375))
- #35375 no smart cast needed on the search outcome ([#35375](https://github.com/whoz-oss/coday/issues/35375))
- #35375 summary is plain Markdown, asked as text and normalized ([#35375](https://github.com/whoz-oss/coday/issues/35375))
- #35375 address human review of PR 1665 ([#35375](https://github.com/whoz-oss/coday/issues/35375))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.45.0 (2026-11-16)

### 🚀 Features

- #35374 #35676 flowConfiguration on scheduled prompts for loop agents ([#1651](https://github.com/whoz-oss/coday/pull/1651), [#35374](https://github.com/whoz-oss/coday/issues/35374), [#35676](https://github.com/whoz-oss/coday/issues/35676))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.44.0 (2026-11-16)

### 🚀 Features

- **agentos-service:** #35374 add SearchAgentUsersTool ([#1644](https://github.com/whoz-oss/coday/pull/1644), [#35374](https://github.com/whoz-oss/coday/issues/35374))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.43.0 (2026-11-16)

### 🚀 Features

- **agentos-service:** #35374 started cases inherit the scheduled prompt of the calling case ([#1645](https://github.com/whoz-oss/coday/pull/1645), [#35374](https://github.com/whoz-oss/coday/issues/35374))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.42.0 (2026-11-10)

### 🚀 Features

- wz-35031 - handle mentions with link ([1e77d1072](https://github.com/whoz-oss/coday/commit/1e77d1072))
- wz-35031 - PR review ([23560c2f4](https://github.com/whoz-oss/coday/commit/23560c2f4))
- wz-35031 - PR review ([21007e15d](https://github.com/whoz-oss/coday/commit/21007e15d))
- wz-35031 - handle mentions with link ([#1529](https://github.com/whoz-oss/coday/pull/1529))

### 🩹 Fixes

- wz-35031 address review on agent mention parsing ([3bd518862](https://github.com/whoz-oss/coday/commit/3bd518862))
- wz-35031 address review comments on mention parsing and its tests ([1e74eeb84](https://github.com/whoz-oss/coday/commit/1e74eeb84))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.41.0 (2026-11-09)

### 🚀 Features

- wz-35528 - add 50000 member limit to user groups ([84e0639cc](https://github.com/whoz-oss/coday/commit/84e0639cc))
- wz-35528 - add 50000 member limit to user groups ([#1601](https://github.com/whoz-oss/coday/pull/1601))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz
- thomas.martin @thomas-martin-whoz

## 3.40.1 (2026-10-26)

### 🩹 Fixes

- trigger release for WZ-35787 ([11e62cc7d](https://github.com/whoz-oss/coday/commit/11e62cc7d))
- trigger release for WZ-35787 ([#1491](https://github.com/whoz-oss/coday/pull/1491))

### 🔥 Performance

- WZ-35787 - anchor unread count query on User ([c6dcd2f77](https://github.com/whoz-oss/coday/commit/c6dcd2f77))
- WZ-35787 - anchor unread count query on User ([#1489](https://github.com/whoz-oss/coday/pull/1489))

### ❤️ Thank You

- mbarroux @mickael-barroux-whoz
- Mickaël Barroux @mickael-barroux-whoz

## 3.40.0 (2026-10-22)

### 🚀 Features

- reopen a terminated case (service + API) ([#1476](https://github.com/whoz-oss/coday/pull/1476))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.39.0 (2026-10-21)

### 🚀 Features

- **agentos-service:** #WZ-35441 FreeCaseStarter Tool ([#1450](https://github.com/whoz-oss/coday/pull/1450))

### ❤️ Thank You

- Frédéric Delsert @frederic-delsert-whoz

## 3.38.1 (2026-10-20)

### 🩹 Fixes

- **agentos:** fix namespace member role changes failing with a 500 ([#1342](https://github.com/whoz-oss/coday/pull/1342))

### ❤️ Thank You

- selim-bensenouci-ep-whoz @selimbensenouciep-prog

## 3.38.0 (2026-10-20)

### 🚀 Features

- #35527 bind Forge Agents to the case worktree for files and commands ([#1463](https://github.com/whoz-oss/coday/pull/1463), [#35527](https://github.com/whoz-oss/coday/issues/35527))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 3.37.0 (2026-10-20)

### 🚀 Features

- wz-35442 - user group list member tool ([#1451](https://github.com/whoz-oss/coday/pull/1451))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.36.1 (2026-10-19)

### 🩹 Fixes

- **server:** close the client connection when AgentOS drops a proxied stream ([#1468](https://github.com/whoz-oss/coday/pull/1468))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 3.36.0 (2026-10-19)

### 🚀 Features

- **agentos-service:** answer with more links ([#1464](https://github.com/whoz-oss/coday/pull/1464))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz

## 3.35.2 (2026-10-15)

### 🩹 Fixes

- **agentos-service:** #35451 transform ResponseStatusException to AgentOs <Status>Exception ([#1449](https://github.com/whoz-oss/coday/pull/1449), [#35451](https://github.com/whoz-oss/coday/issues/35451))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.35.1 (2026-10-15)

### 🩹 Fixes

- #1405 display the user's answer to a queryUser question in the case chat ([#1406](https://github.com/whoz-oss/coday/pull/1406), [#1405](https://github.com/whoz-oss/coday/issues/1405))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.35.0 (2026-10-14)

### 🚀 Features

- **agentos-service:** improve intention generation tool name ([#1448](https://github.com/whoz-oss/coday/pull/1448))

### 🔥 Performance

- **agentos:** share one Neo4j test harness across Spring test contexts ([#1440](https://github.com/whoz-oss/coday/pull/1440))

### ❤️ Thank You

- selim-bensenouci-ep-whoz
- Yannick Bridé @yannick-bride-whoz

## 3.34.1 (2026-10-13)

### 🩹 Fixes

- **agentos-service:** stop now ends the agent's turn at once ([#1442](https://github.com/whoz-oss/coday/pull/1442))

### ❤️ Thank You

- Frédéric Delsert @frederic-delsert-whoz

## 3.34.0 (2026-10-13)

### 🚀 Features

- #1425 #34871 add integration configuration on query user ([#1428](https://github.com/whoz-oss/coday/pull/1428), [#1425](https://github.com/whoz-oss/coday/issues/1425), [#34871](https://github.com/whoz-oss/coday/issues/34871))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.33.1 (2026-10-13)

### 🩹 Fixes

- **agentos:** skip workspace requests when Git workspaces are disabled ([#1438](https://github.com/whoz-oss/coday/pull/1438))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 3.33.0 (2026-10-12)

### 🚀 Features

- update anthropic and google models ([d0f41fb1](https://github.com/whoz-oss/coday/commit/d0f41fb1))
- update anthropic and google models ([#1441](https://github.com/whoz-oss/coday/pull/1441))

### ❤️ Thank You

- David Palita

## 3.32.0 (2026-10-12)

### 🚀 Features

- **agentos-service:** try to change tool balis to have more consiste… ([#1439](https://github.com/whoz-oss/coday/pull/1439))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz

## 3.31.0 (2026-10-12)

### 🚀 Features

- wz-35120 - CREATED status ([#1434](https://github.com/whoz-oss/coday/pull/1434))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.30.0 (2026-10-09)

### 🚀 Features

- **agentos:** #WZ-35090 AgentLoop V0 : one case per tool result row ([#1414](https://github.com/whoz-oss/coday/pull/1414))

### ❤️ Thank You

- Frédéric Delsert @frederic-delsert-whoz
- thomas.martin @thomas-martin-whoz

## 3.29.0 (2026-10-09)

### 🚀 Features

- wz-35120 - add CREATED status ([#1435](https://github.com/whoz-oss/coday/pull/1435))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.28.0 (2026-10-08)

### 🚀 Features

- **agentos-service:** more resilient generate intent ([a77e7286](https://github.com/whoz-oss/coday/commit/a77e7286))
- **agentos-service:** close balis ([90125107](https://github.com/whoz-oss/coday/commit/90125107))
- **agentos-service:** more resilient generate intent ([#1424](https://github.com/whoz-oss/coday/pull/1424))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 3.27.0 (2026-10-07)

### 🚀 Features

- wz-35270 - batch translate API ([#1422](https://github.com/whoz-oss/coday/pull/1422))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.26.0 (2026-10-06)

### 🚀 Features

- **agentos:** inspect workspace changes and participating agents ([#1370](https://github.com/whoz-oss/coday/pull/1370))

### ❤️ Thank You

- ctraon
- selim
- selim-bensenouci-ep-whoz

## 3.25.0 (2026-10-06)

### 🚀 Features

- **agentos:** observe workspace branches and pull requests ([#1369](https://github.com/whoz-oss/coday/pull/1369))

### ❤️ Thank You

- ctraon
- selim
- selim-bensenouci-ep-whoz

## 3.24.0 (2026-10-06)

### 🚀 Features

- **agentos:** activate optional case-family worktrees ([#1368](https://github.com/whoz-oss/coday/pull/1368))

### ❤️ Thank You

- ctraon
- selim
- selim-bensenouci-ep-whoz

## 3.23.0 (2026-10-06)

### 🚀 Features

- **agentos:** configure global and per-agent delegation timeouts ([#1338](https://github.com/whoz-oss/coday/pull/1338))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 3.22.0 (2026-10-06)

### 🚀 Features

- **agentos:** resolve case-family workspaces and gate their runs behind a flag ([#1367](https://github.com/whoz-oss/coday/pull/1367))

### ❤️ Thank You

- ctraon
- selim-bensenouci-ep-whoz

## 3.21.0 (2026-10-01)

### 🚀 Features

- **agentos-service:** improve thinking process for intention ([6858e570](https://github.com/whoz-oss/coday/commit/6858e570))
- **agentos-service:** null safe ([9c47b185](https://github.com/whoz-oss/coday/commit/9c47b185))
- **agentos-service:** and fix 's' in instructions ([910b00c6](https://github.com/whoz-oss/coday/commit/910b00c6))
- **agentos-service:** null safe ([651a7965](https://github.com/whoz-oss/coday/commit/651a7965))
- **agentos-service:** improve thinking process for intention ([#1404](https://github.com/whoz-oss/coday/pull/1404))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 3.20.0 (2026-10-01)

### 🚀 Features

- wz-35088 - structured output in tool invoke UI and endpoint ([#1403](https://github.com/whoz-oss/coday/pull/1403))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.19.0 (2026-09-30)

### 🚀 Features

- wz-35088 - add test endpoint and UI for tool calls ([#1395](https://github.com/whoz-oss/coday/pull/1395))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.18.0 (2026-09-30)

### 🚀 Features

- introduce UsageRecord entity, persistence, service and controller ([a71fc3e9](https://github.com/whoz-oss/coday/commit/a71fc3e9))
- regen openapi and api-client ([0299f1a8](https://github.com/whoz-oss/coday/commit/0299f1a8))
- add sumCostByCaseTreeSince — cost sum for a case tree from a given instant ([1e4c8f0d](https://github.com/whoz-oss/coday/commit/1e4c8f0d))
- regen openapi and api-client ([83f4de1c](https://github.com/whoz-oss/coday/commit/83f4de1c))
- pr-review ([6abdb14c](https://github.com/whoz-oss/coday/commit/6abdb14c))
- **agentos:** complete usage tracking and cost confirmation ([4c45eece](https://github.com/whoz-oss/coday/commit/4c45eece))
- **agentos:** make usage tracking explicitly opt-in ([2a42524e](https://github.com/whoz-oss/coday/commit/2a42524e))
- **agentos:** complete usage tracking, monitoring and cost confirmation ([#1358](https://github.com/whoz-oss/coday/pull/1358))

### 🩹 Fixes

- correct UsageRecord permissions — drop getById, restrict namespace aggregates to ADMIN ([68bf6653](https://github.com/whoz-oss/coday/commit/68bf6653))
- address review comments on UsageRecord PR ([baac24dd](https://github.com/whoz-oss/coday/commit/baac24dd))
- #1309 address Vincent's review — timestamp explicit, collect comment ([#1309](https://github.com/whoz-oss/coday/issues/1309))
- align generated usage aggregate contract ([93e5bbab](https://github.com/whoz-oss/coday/commit/93e5bbab))
- wz-34476 Refresh case usage on distinct agent message events ([926f3e46](https://github.com/whoz-oss/coday/commit/926f3e46))
- wz-34476 Refactor delegation timeout and terminal status handling ([fbb3ba5f](https://github.com/whoz-oss/coday/commit/fbb3ba5f))
- wz-34476: correct test ([73df739c](https://github.com/whoz-oss/coday/commit/73df739c))
- **agentos:** preserve graceful interruption and fix usage template lint ([bf2d6d1c](https://github.com/whoz-oss/coday/commit/bf2d6d1c))
- **agentos:** preserve tool history when stopping a cost pause ([10bc512c](https://github.com/whoz-oss/coday/commit/10bc512c))
- **agentos:** record terminal tool failures in usage ([c264ff26](https://github.com/whoz-oss/coday/commit/c264ff26))
- **agentos:** refresh cost confirmations during active runs ([e5081fe6](https://github.com/whoz-oss/coday/commit/e5081fe6))
- **agentos:** release cost sessions when run startup fails ([7ca3e1bb](https://github.com/whoz-oss/coday/commit/7ca3e1bb))
- **agentos:** tolerate analytics outages for uncapped runs ([df60f80a](https://github.com/whoz-oss/coday/commit/df60f80a))
- **agentos:** show ancestor cost pauses in child conversations ([445a5951](https://github.com/whoz-oss/coday/commit/445a5951))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz
- selim-bensenouci-ep-whoz @selimbensenouciep-prog
- selimbensenouciep-prog
- vincent.audibert

## 3.17.0 (2026-09-30)

### 🚀 Features

- #WZ-35099 add externalMetadata to ScheduledPrompt ([#1400](https://github.com/whoz-oss/coday/pull/1400))

### ❤️ Thank You

- Frédéric Delsert @frederic-delsert-whoz

## 3.16.0 (2026-09-30)

### 🚀 Features

- **agentos:** browse Exchange directories reliably ([#1366](https://github.com/whoz-oss/coday/pull/1366))

### ❤️ Thank You

- ctraon
- selim
- selim-bensenouci-ep-whoz

## 3.15.1 (2026-09-30)

### 🩹 Fixes

- #1271 Resume multiple answered questions sequentially ([#1273](https://github.com/whoz-oss/coday/pull/1273), [#1271](https://github.com/whoz-oss/coday/issues/1271))

### ❤️ Thank You

- Benjamin VALDES @benjamin-valdes-whoz
- vincent.couturier @vincent-couturier-whoz

## 3.15.0 (2026-09-30)

### 🚀 Features

- **agentos:** configure optional namespace Git repositories ([#1365](https://github.com/whoz-oss/coday/pull/1365))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 3.14.0 (2026-09-30)

### 🚀 Features

- **agentos:** add managed Git execution and repository storage ([#1364](https://github.com/whoz-oss/coday/pull/1364))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 3.13.0 (2026-09-29)

### 🚀 Features

- wz-35088 - structured output for tools ([#1392](https://github.com/whoz-oss/coday/pull/1392))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.12.0 (2026-09-28)

### 🚀 Features

- define a default platform-level runCostThreshold ([a0c635fa](https://github.com/whoz-oss/coday/commit/a0c635fa))
- define a default namespace-level runCostThreshold ([6cbc5d4a](https://github.com/whoz-oss/coday/commit/6cbc5d4a))
- define a default case-level runCostThreshold ([4dd5057b](https://github.com/whoz-oss/coday/commit/4dd5057b))
- regen openapi and api-client ([ca5be3ef](https://github.com/whoz-oss/coday/commit/ca5be3ef))
- add front for runCostThreshold ([c2e96650](https://github.com/whoz-oss/coday/commit/c2e96650))
- apply runCostThreshold to case creation and manual update ([f3e97316](https://github.com/whoz-oss/coday/commit/f3e97316))
- make case runCostThreshold editable on case ([16e628d5](https://github.com/whoz-oss/coday/commit/16e628d5))
- add default runCostThreshold for Coday ([ce5472bd](https://github.com/whoz-oss/coday/commit/ce5472bd))
- regen openapi and rework default coday env var ([df10d7e6](https://github.com/whoz-oss/coday/commit/df10d7e6))
- pr-review ([d088eb03](https://github.com/whoz-oss/coday/commit/d088eb03))
- #WZ-34476 add runCostThreshold to platform, namespace, and case ([#1301](https://github.com/whoz-oss/coday/pull/1301))

### 🩹 Fixes

- test NamespaceServiceImplSpec.kt ([74a7a5b4](https://github.com/whoz-oss/coday/commit/74a7a5b4))
- test CaseServiceImplSpec.kt ([23a55197](https://github.com/whoz-oss/coday/commit/23a55197))
- #WZ-34476 address frontend review comments on run cost threshold ([b5c2655b](https://github.com/whoz-oss/coday/commit/b5c2655b))
- #WZ-34476 preserve runCostThreshold on case creation and reject negative values ([b171078c](https://github.com/whoz-oss/coday/commit/b171078c))
- serialize case edits and restore confirmed state on failure ([623831f7](https://github.com/whoz-oss/coday/commit/623831f7))
- preserve explicit AgentOS environment fallbacks ([2116b4a9](https://github.com/whoz-oss/coday/commit/2116b4a9))
- #1290 remove unused import ([#1290](https://github.com/whoz-oss/coday/issues/1290))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz
- selim-bensenouci-ep-whoz @selimbensenouciep-prog
- selimbensenouciep-prog
- vincent.audibert

## 3.11.0 (2026-09-26)

### 🚀 Features

- #1290 add delegation lifecycle events ([#1324](https://github.com/whoz-oss/coday/pull/1324), [#1290](https://github.com/whoz-oss/coday/issues/1290))

### ❤️ Thank You

- Benjamin VALDES @benjamin-valdes-whoz

## 3.10.1 (2026-09-25)

### 🩹 Fixes

- restore clean input state on thread resume ([9a9a4052](https://github.com/whoz-oss/coday/commit/9a9a4052))
- restore clean input state on thread resume ([#1384](https://github.com/whoz-oss/coday/pull/1384))

### ❤️ Thank You

- Romain Petit

## 3.10.0 (2026-09-25)

### 🚀 Features

- display running delegation count in thinking loader ([cdf862f8](https://github.com/whoz-oss/coday/commit/cdf862f8))
- display running delegation count in thinking loader ([#1227](https://github.com/whoz-oss/coday/pull/1227))

### ❤️ Thank You

- Romain Petit

## 3.9.0 (2026-09-25)

### 🚀 Features

- status icone on delegate thread chat box ([138d2f74](https://github.com/whoz-oss/coday/commit/138d2f74))
- delegation status event and inline status icon ([#1226](https://github.com/whoz-oss/coday/pull/1226))

### ❤️ Thank You

- Romain Petit

## 3.8.0 (2026-09-24)

### 🚀 Features

- **agentos-service:** improve intention and recall available agents ([4fac9d2f](https://github.com/whoz-oss/coday/commit/4fac9d2f))
- **agentos-service:** improve intention and recall available agents ([#1383](https://github.com/whoz-oss/coday/pull/1383))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 3.7.1 (2026-09-24)

### 🩹 Fixes

- wz-34403 - fix case title and first message translation ([#1382](https://github.com/whoz-oss/coday/pull/1382))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.7.0 (2026-09-24)

### 🚀 Features

- wz-34403 - use preferred language in scheduled cases ([#1378](https://github.com/whoz-oss/coday/pull/1378))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.6.2 (2026-09-24)

### 🩹 Fixes

- add Neo4j index on ScheduledPrompt.modified ([d7be44e8](https://github.com/whoz-oss/coday/commit/d7be44e8))
- add Neo4j index on ScheduledPrompt.modified ([#1381](https://github.com/whoz-oss/coday/pull/1381))

### ❤️ Thank You

- Mathieu De Armey @mathieu-de-armey-whoz
- mathieu_dearmey @mathieu-de-armey-whoz

## 3.6.1 (2026-09-24)

### 🩹 Fixes

- #WZ-34777 guard case creation against users who lost agent access ([#1373](https://github.com/whoz-oss/coday/pull/1373))

### ❤️ Thank You

- Frédéric Delsert @frederic-delsert-whoz

## 3.6.0 (2026-09-24)

### 🚀 Features

- #1375 delta-sync support for ScheduledPrompts (withRemoved, modifiedSince) ([#1376](https://github.com/whoz-oss/coday/pull/1376), [#1375](https://github.com/whoz-oss/coday/issues/1375))

### ❤️ Thank You

- Mathieu De Armey @mathieu-de-armey-whoz

## 3.5.0 (2026-09-23)

### 🚀 Features

- introduce UsageRecord entity, persistence, service and controller ([#1309](https://github.com/whoz-oss/coday/pull/1309))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- selim-bensenouci-ep-whoz @selimbensenouciep-prog
- vincent-audibert-whoz

## 3.4.0 (2026-09-23)

### 🚀 Features

- wz-34403 - add language support in agentOS ([#1374](https://github.com/whoz-oss/coday/pull/1374))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

## 3.3.1 (2026-09-23)

### 🩹 Fixes

- revert requesty provider config mistakenly added to agents ([#1352](https://github.com/whoz-oss/coday/pull/1352))
- revert requesty provider config mistakenly added to agents ([#1352](https://github.com/whoz-oss/coday/pull/1352), [#1353](https://github.com/whoz-oss/coday/pull/1353))
- **agentos-service:** remove use of dynamic label on PermissionNodeNeo4jRepository.kt 34948 ([#1354](https://github.com/whoz-oss/coday/pull/1354))

### ❤️ Thank You

- leo
- leo-punsola-whoz @leo-punsola-whoz
- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.3.0 (2026-09-22)

### 🚀 Features

- #wz-34476 add contextWindow, maxCompletionTokens and pricing fields to AiModel ([#1305](https://github.com/whoz-oss/coday/pull/1305))

### ❤️ Thank You

- selim-bensenouci-ep-whoz @selimbensenouciep-prog
- vincent-audibert-whoz

## 3.2.1 (2026-09-22)

### 🩹 Fixes

- #WZ-34801 Cascade agent soft-delete and disable to its scheduled prompts ([#1346](https://github.com/whoz-oss/coday/pull/1346))

### ❤️ Thank You

- Frédéric Delsert @frederic-delsert-whoz

## 3.2.0 (2026-09-21)

### 🚀 Features

- **agentos-service:** #34892 inject redirect guideline into planning prompt ([#1348](https://github.com/whoz-oss/coday/pull/1348), [#34892](https://github.com/whoz-oss/coday/issues/34892))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 3.1.0 (2026-09-21)

### 🚀 Features

- wz-34857 - blacklist in redirect tool plugin ([#1347](https://github.com/whoz-oss/coday/pull/1347))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

# 3.0.0 (2026-09-18)

### 🚀 Features

- #1275 filesystem skill catalog discovery and prompt injection ([#1275](https://github.com/whoz-oss/coday/issues/1275))
- #1275 promote Skill to Entity with Neo4j persistence layer ([#1275](https://github.com/whoz-oss/coday/issues/1275))
- add skill discovery and agent capability composition ([2c4b9794](https://github.com/whoz-oss/coday/commit/2c4b9794))
- #1275 filesystem skill catalog discovery and prompt injection ([#1277](https://github.com/whoz-oss/coday/pull/1277), [#1275](https://github.com/whoz-oss/coday/issues/1275))
- ⚠️  **skill:** authorize filesystem-backed skills and harden resource reads ([83bab738](https://github.com/whoz-oss/coday/commit/83bab738))

### 🩹 Fixes

- #1275 revert out-of-scope AgentConfigController changes ([#1275](https://github.com/whoz-oss/coday/issues/1275))
- #1275 harden SkillResolver and document skill trust boundary ([#1275](https://github.com/whoz-oss/coday/issues/1275))
- stabilize scheduled prompt batch scenario mock ([2d466e41](https://github.com/whoz-oss/coday/commit/2d466e41))

### ⚠️  Breaking Changes

- **skill:** authorize filesystem-backed skills and harden resource reads  ([83bab738](https://github.com/whoz-oss/coday/commit/83bab738))

### ❤️ Thank You

- leo
- leo-punsola-whoz @leo-punsola-whoz

## 2.1.1 (2026-09-18)

### 🩹 Fixes

- #1317 surface provider error body on streaming path ([#1318](https://github.com/whoz-oss/coday/pull/1318), [#1317](https://github.com/whoz-oss/coday/issues/1317))

### ❤️ Thank You

- vincent-audibert-whoz

## 2.1.0 (2026-09-17)

### 🚀 Features

- 1344 - remove kill button from agentos ui ([#1345](https://github.com/whoz-oss/coday/pull/1345))

### ❤️ Thank You

- thomas-martin-whoz @thomas-martin-whoz

# 2.0.0 (2026-09-16)

### 🩹 Fixes

- ⚠️  #WZ-34456 populate startedAt, typed UserContextResult, explicit error handling ([#1334](https://github.com/whoz-oss/coday/pull/1334))

### ⚠️  Breaking Changes

- #WZ-34456 populate startedAt, typed UserContextResult, explicit error handling  ([#1334](https://github.com/whoz-oss/coday/pull/1334))
  ** `UserContextProvider.provideUserContext `now
  returns `UserContextResult` instead of `Map<String, Any?>?`. Plugin
  implementations must be updated to return `UserContextResult.Success` /
  `PermanentFailure` / `TransientFailure` instead of a raw map.
  - Set `startedAt = now` in
  `Neo4jScheduledPromptUserRunRepository.claimBatch` so the field is
  populated when a `UserRun` transitions from `PENDING` to `RUNNING`
  - Introduce `UserContextResult` sealed class (Success/PermanentFailure
  /TransientFailure) in the SDK, replacing the opaque `Map<String, Any?>?`
  return type of `UserContextProvider.provideUserContext`, errors are now
  explicit and always logged instead of being silently absorbed as `null`
  - `ScheduledPromptExecutor.resolveSessionContext` dispatches on
  `UserContextResult`: PermanentFailure -> marks `UserRun` `FAILED`
  immediately; `TransientFailure` -> leaves `UserRun` `RUNNING` for
  lease-based reclaim; unexpected exception -> treated as transient with a
  warn log
  Local testing:
  > 2026-09-15 11:43:02 - [Executor]
  UserRun=5141a12a-2fdf-4543-bbfd-1d6cc108ef1d
  user=914b4ea6-b23b-4bfc-bd8e-431ea5ee03fc — transient context failure,
  leaving RUNNING for lease-based reclaim. Reason: Failed to connect to
  copilot/127.0.0.1:80"
  M	agentos/agentos-sdk/src/main/kotlin/io/whozoss/agentos/sdk/scheduledPrompt/UserContextProvider.kt
  A	agentos/agentos-sdk/src/main/kotlin/io/whozoss/agentos/sdk/scheduledPrompt/UserContextResult.kt
  M	agentos/agentos-service/src/main/kotlin/io/whozoss/agentos/scheduledPrompt/Neo4jScheduledPromptUserRunRepository.kt
  M	agentos/agentos-service/src/main/kotlin/io/whozoss/agentos/scheduledPrompt/ScheduledPromptExecutor.kt
  M	agentos/agentos-service/src/test/kotlin/io/whozoss/agentos/persistence/neo4j/AbstractScheduledPromptUserRunPersistenceSpec.kt
  M	agentos/agentos-service/src/test/kotlin/io/whozoss/agentos/scheduledPrompt/InMemoryScheduledPromptUserRunRepository.kt
  M	agentos/agentos-service/src/test/kotlin/io/whozoss/agentos/scheduledPrompt/ScheduledPromptExecutorUnitSpec.kt

### ❤️ Thank You

- Frédéric Delsert @frederic-delsert-whoz

## 1.3.7 (2026-09-14)

### 🩹 Fixes

- bump bundled version to 1.3.6 ([00e21ee4](https://github.com/whoz-oss/coday/commit/00e21ee4))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 1.3.6 (2026-09-14)

### 🩹 Fixes

- **agentos:** allow sharing agents across user groups ([#1336](https://github.com/whoz-oss/coday/pull/1336))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 1.3.5 (2026-09-14)

### 🚀 Features

- **agentos:** #1053 HTTP_API plugin exposing OpenAPI-described APIs as agent tools ([#1328](https://github.com/whoz-oss/coday/pull/1328), [#1053](https://github.com/whoz-oss/coday/issues/1053))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 1.3.4 (2026-09-14)

### 🩹 Fixes

- ⚠️  **agentos:** harmonize Integration Config scope filtering ([#1335](https://github.com/whoz-oss/coday/pull/1335))

### ⚠️  Breaking Changes

- **agentos:** harmonize Integration Config scope filtering  ([#1335](https://github.com/whoz-oss/coday/pull/1335))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 1.3.3 (2026-09-14)

### 🩹 Fixes

- **agentos:** load platform Auth Settings with explicit scope ([#1333](https://github.com/whoz-oss/coday/pull/1333))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 1.3.2 (2026-09-14)

### 🚀 Features

- **agentos:** #1053 deliver static AuthSetting credentials to plugins and deny user-scoped network integrations ([#1314](https://github.com/whoz-oss/coday/pull/1314), [#1053](https://github.com/whoz-oss/coday/issues/1053))
- **agentos:** #1053 credentialType-driven MCP_HTTP auth header and URL validation ([#1315](https://github.com/whoz-oss/coday/pull/1315), [#1053](https://github.com/whoz-oss/coday/issues/1053))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 1.3.1 (2026-09-11)

### 🩹 Fixes

- **agentos:** #34532 add missing Neo4j indexes and id-uniqueness constraints ([#1330](https://github.com/whoz-oss/coday/pull/1330), [#34532](https://github.com/whoz-oss/coday/issues/34532))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 1.3.0 (2026-09-11)

### 🚀 Features

- #1291 Expose execution diagnostics in case conversations ([#1291](https://github.com/whoz-oss/coday/issues/1291))
- #1291 improve tool calls display in case events ([#1291](https://github.com/whoz-oss/coday/issues/1291))
- #1291 Add tool calls toggle to case shell menus ([#1291](https://github.com/whoz-oss/coday/issues/1291))
- add loading state to DsEntityListComponent ([3c801bf5](https://github.com/whoz-oss/coday/commit/3c801bf5))
- #1291 Add loading state ([#1291](https://github.com/whoz-oss/coday/issues/1291))
- #1291 Add loading state ([#1291](https://github.com/whoz-oss/coday/issues/1291))

### 🩹 Fixes

- #1291 fix tool call args JSON formatting and readability ([#1291](https://github.com/whoz-oss/coday/issues/1291))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz

## 1.2.3 (2026-09-10)

### 🩹 Fixes

- #1320 keep dynamic client registration during in-progress OAuth flow ([#1320](https://github.com/whoz-oss/coday/issues/1320))

### ❤️ Thank You

- Charles Monot @charles-monot-whoz

## 1.2.2 (2026-09-09)

### 🩹 Fixes

- #1322 sort tools by name for stable prompt cache prefix ([#1323](https://github.com/whoz-oss/coday/pull/1323), [#1322](https://github.com/whoz-oss/coday/issues/1322))

### ❤️ Thank You

- vincent-audibert-whoz

## 1.2.1 (2026-09-09)

### 🚀 Features

- **agentos:** #WZ-34091 restrict scheduler execution to off-peak time windows ([#1282](https://github.com/whoz-oss/coday/pull/1282))

### ❤️ Thank You

- Frédéric Delsert @frederic-delsert-whoz
- vincent.couturier @vincent-couturier-whoz

## 1.2.0 (2026-09-09)

### 🚀 Features

- #1292 persist resolved model on agent messages ([#1292](https://github.com/whoz-oss/coday/issues/1292))
- #1292 persist resolved model on agent messages ([#1319](https://github.com/whoz-oss/coday/pull/1319), [#1292](https://github.com/whoz-oss/coday/issues/1292))

### 🩹 Fixes

- #1298 de-emphasize agent model attribution ([#1298](https://github.com/whoz-oss/coday/issues/1298))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 1.1.5 (2026-09-09)

### 🩹 Fixes

- #1299 fix case chat message wrapping and composer resizing ([#1299](https://github.com/whoz-oss/coday/issues/1299))
- #1299 Fix case chat composer width and resize on input ([#1299](https://github.com/whoz-oss/coday/issues/1299))
- #1299 Auto-resize case composer textarea ([#1299](https://github.com/whoz-oss/coday/issues/1299))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz

## 1.1.4 (2026-09-08)

### 🩹 Fixes

- bump bundled version to 1.1.3 ([#1316](https://github.com/whoz-oss/coday/pull/1316))

### ❤️ Thank You

- vincent-audibert-whoz

## 1.1.3 (2026-09-08)

### 🩹 Fixes

- #1311 add uniqueness constraint on Credential (userId, authSettingId) ([#1312](https://github.com/whoz-oss/coday/pull/1312), [#1311](https://github.com/whoz-oss/coday/issues/1311))

### ❤️ Thank You

- vincent-audibert-whoz

## 1.1.2 (2026-09-08)

### 🩹 Fixes

- #1310 MCP HTTP root endpoint unreachable due to forced SDK default ([#1313](https://github.com/whoz-oss/coday/pull/1313), [#1310](https://github.com/whoz-oss/coday/issues/1310))

### ❤️ Thank You

- vincent-audibert-whoz

## 1.1.1 (2026-09-08)

### 🩹 Fixes

- **agentos:** return tool failures to the llm instead of aborting the run ([#1308](https://github.com/whoz-oss/coday/pull/1308))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 1.1.0 (2026-09-08)

### 🚀 Features

- wz-30464 - fix migration flag ([#1306](https://github.com/whoz-oss/coday/pull/1306))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

# 1.0.0 (2026-09-08)

### 🚀 Features

- ⚠️  wz-33132 - fix bugs found in integration ([#1302](https://github.com/whoz-oss/coday/pull/1302))

### 🩹 Fixes

- move legacy H1 changelog entries to docs to unblock 1.0.0 release ([8c295c76](https://github.com/whoz-oss/coday/commit/8c295c76))
- move legacy H1 changelog entries to docs to unblock 1.0.0 release ([#1307](https://github.com/whoz-oss/coday/pull/1307))

### ⚠️  Breaking Changes

- wz-33132 - fix bugs found in integration  ([#1302](https://github.com/whoz-oss/coday/pull/1302))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey
- Thomas MARTIN @thomasmartin-whoz

## 0.251.2 (2026-09-08)

### 🚀 Features

- ⚠️  **agentos:** breaking change - remove date on case title of scheduled cases ([#1304](https://github.com/whoz-oss/coday/pull/1304))

### ⚠️  Breaking Changes

- **agentos:** breaking change - remove date on case title of scheduled cases  ([#1304](https://github.com/whoz-oss/coday/pull/1304))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.251.1 (2026-09-07)

### 🩹 Fixes

- bump bundled agentos version to incorporate anthropic cache option ([#1288](https://github.com/whoz-oss/coday/pull/1288))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.251.0 (2026-09-07)

### 🚀 Features

- enable Anthropic prompt caching (CONVERSATION_HISTORY strategy) ([#1287](https://github.com/whoz-oss/coday/pull/1287))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.250.1 (2026-09-07)

### 🩹 Fixes

- correct context gauge glass color in dark themes ([#1284](https://github.com/whoz-oss/coday/pull/1284))

### ❤️ Thank You

- Romain Petit

## 0.250.0 (2026-09-03)

### 🚀 Features

- #34228 add WhatsNext tool to REDIRECT integration ([#1270](https://github.com/whoz-oss/coday/pull/1270), [#34228](https://github.com/whoz-oss/coday/issues/34228))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.249.19 (2026-09-03)

### 🩹 Fixes

- **release:** restore minor bump for feat commits after nx 23 migration ([ec697413](https://github.com/whoz-oss/coday/commit/ec697413))
- **release:** restore minor bump for feat commits after nx 23 migration ([#1279](https://github.com/whoz-oss/coday/pull/1279), [#1278](https://github.com/whoz-oss/coday/issues/1278))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.249.18 (2026-09-03)

### 🩹 Fixes

- authSettingName missing from IntegrationConfig YAML export and filesystem load ([#1267](https://github.com/whoz-oss/coday/pull/1267))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.249.17 (2026-09-02)

### 🚀 Features

- wz-30464: fix agentos-ui for prompt translations ([#1276](https://github.com/whoz-oss/coday/pull/1276))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.249.16 (2026-09-02)

### 🚀 Features

- wz-30464: prompt translations ([#1253](https://github.com/whoz-oss/coday/pull/1253))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz
- vincent.audibert

## 0.249.15 (2026-09-02)

### 🚀 Features

- wz-32132: read cases tracking ([#1260](https://github.com/whoz-oss/coday/pull/1260))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.249.14 (2026-09-02)

### 🚀 Features

- #1235 Add queryUser tool and resume agents after answers ([#1235](https://github.com/whoz-oss/coday/issues/1235))
- #1236 Extract QuestionEvent prompt rendering helper ([#1236](https://github.com/whoz-oss/coday/issues/1236))
- #1235 Add queryUser tool and resume agents after answers ([#1236](https://github.com/whoz-oss/coday/pull/1236), [#1235](https://github.com/whoz-oss/coday/issues/1235))

### 🩹 Fixes

- #1235 disable queryUser tool by default (review VA) ([#1235](https://github.com/whoz-oss/coday/issues/1235))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.249.13 (2026-09-02)

### 🚀 Features

- wz-34012: identify scheduler that initiated a case ([#1254](https://github.com/whoz-oss/coday/pull/1254))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.249.12 (2026-09-01)

### 🩹 Fixes

- kill AgentOS child process on Node.js unclean exit to prevent Neo4j store_lock orphan ([#1266](https://github.com/whoz-oss/coday/pull/1266))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.249.11 (2026-09-01)

### 🩹 Fixes

- discard stale MCP OAuth client registration when tokens are absent ([#1265](https://github.com/whoz-oss/coday/pull/1265))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.249.10 (2026-09-01)

### 🩹 Fixes

- avoid openapi gen port collision ([#1264](https://github.com/whoz-oss/coday/pull/1264))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.249.9 (2026-08-31)

### 🩹 Fixes

- build front ([#1262](https://github.com/whoz-oss/coday/pull/1262))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.249.8 (2026-08-28)

### 🚀 Features

- #33829 share a case with other users (multi-user case) ([#1248](https://github.com/whoz-oss/coday/pull/1248), [#33829](https://github.com/whoz-oss/coday/issues/33829))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.249.7 (2026-08-28)

### 🚀 Features

- bump bundled version to 0.249.0 ([#1249](https://github.com/whoz-oss/coday/pull/1249))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.249.6 (2026-08-28)

### 🩹 Fixes

- **agentos-ui:** add infinite scroll to ds-entity-list to prevent freeze on large user lists ([35a8c9fc](https://github.com/whoz-oss/coday/commit/35a8c9fc))
- **agentos-ui:** add infinite scroll to ds-entity-list to prevent freeze on large user lists ([#1259](https://github.com/whoz-oss/coday/pull/1259), [#1258](https://github.com/whoz-oss/coday/issues/1258))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.249.5 (2026-08-28)

### 🩹 Fixes

- remove $safeNavigationMigration (remaining from ng migration) ([1fd5b3a1](https://github.com/whoz-oss/coday/commit/1fd5b3a1))
- remove $safeNavigationMigration (remaining from ng migration) ([#1257](https://github.com/whoz-oss/coday/pull/1257))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.249.4 (2026-08-28)

### 🩹 Fixes

- disable prompt select while loading in scheduler form ([56f5f10d](https://github.com/whoz-oss/coday/commit/56f5f10d))
- disable prompt select while loading in scheduler form ([#1256](https://github.com/whoz-oss/coday/pull/1256), [#1255](https://github.com/whoz-oss/coday/issues/1255))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.249.3 (2026-08-28)

### 🩹 Fixes

- **agentos:** fix advancedExecution attribut mapping in case of yml agent config #1244 ([#1245](https://github.com/whoz-oss/coday/pull/1245), [#1244](https://github.com/whoz-oss/coday/issues/1244))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.249.2 (2026-08-27)

### 🚀 Features

- nx23 angular22 ([#1252](https://github.com/whoz-oss/coday/pull/1252), [#1251](https://github.com/whoz-oss/coday/issues/1251))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey

## 0.249.1 (2026-08-26)

### 🚀 Features

- **agentos:** add actuator endpoint to disable / enable agentos schedulers #34024 ([#1250](https://github.com/whoz-oss/coday/pull/1250), [#34024](https://github.com/whoz-oss/coday/issues/34024))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.249.0 (2026-08-25)

### 🚀 Features

- #1246 Add batch mark-done for paused tasks and auto-close stale threads ([#1246](https://github.com/whoz-oss/coday/issues/1246))
- #1246 Add batch mark-done for paused tasks and auto-close stale… ([#1247](https://github.com/whoz-oss/coday/pull/1247), [#1246](https://github.com/whoz-oss/coday/issues/1246))

### 🩹 Fixes

- #1246 Stop propagation on task checkbox click ([#1246](https://github.com/whoz-oss/coday/issues/1246))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.248.3 (2026-08-21)

### 🩹 Fixes

- **agentos:** fix missed favorite and role enrichment in case read and list endpoints #33653 ([#1241](https://github.com/whoz-oss/coday/pull/1241), [#33653](https://github.com/whoz-oss/coday/issues/33653))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.248.2 (2026-08-20)

### 🩹 Fixes

- sanitize MCP tool names to comply with Anthropic name pattern ([8b39346f](https://github.com/whoz-oss/coday/commit/8b39346f))

### ❤️ Thank You

- Marc Bouteiller @marc-bouteiller-whoz

## 0.248.1 (2026-08-19)

### 🩹 Fixes

- optimize findFilesByName to prevent TimeoutError on large projects ([14d69846](https://github.com/whoz-oss/coday/commit/14d69846))
- optimize findFilesByName to prevent TimeoutError on large projects ([#1238](https://github.com/whoz-oss/coday/pull/1238))

### ❤️ Thank You

- Alex @alex-whoz

## 0.248.0 (2026-08-14)

### 🚀 Features

- add UserContextProvider SPI and resolver for scheduled case context enrichment ([#1233](https://github.com/whoz-oss/coday/pull/1233))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.247.4 (2026-08-14)

### 🩹 Fixes

- override Spring Boot's ObjectMapper auto-configuration ([#1234](https://github.com/whoz-oss/coday/pull/1234))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.247.3 (2026-08-13)

### 🚀 Features

- **agentos:** add star endpoints and list my cases by parent on SDK #33653 ([#1232](https://github.com/whoz-oss/coday/pull/1232), [#33653](https://github.com/whoz-oss/coday/issues/33653))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.247.2 (2026-08-12)

### 🩹 Fixes

- wz-33620 improve coroutine handling in scheduled prompt UserRun consumption + other fixes ([#1230](https://github.com/whoz-oss/coday/pull/1230))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.247.1 (2026-08-12)

### 🩹 Fixes

- wz-33220 stop agent redirection ping-pong loops in CaseRuntime ([#1209](https://github.com/whoz-oss/coday/pull/1209))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.247.0 (2026-08-07)

### 🚀 Features

- wz-330620 scheduler initiate cases ([#1214](https://github.com/whoz-oss/coday/pull/1214))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.246.0 (2026-08-07)

### 🚀 Features

- agentos background update ([#1225](https://github.com/whoz-oss/coday/pull/1225))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.245.0 (2026-08-07)

### 🚀 Features

- #1188 manage users on namespace with roles ([#1192](https://github.com/whoz-oss/coday/pull/1192), [#1188](https://github.com/whoz-oss/coday/issues/1188))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.244.1 (2026-08-06)

### 🩹 Fixes

- sort by agent name first ([22bd9d12](https://github.com/whoz-oss/coday/commit/22bd9d12))
- sort by agent name first ([#1223](https://github.com/whoz-oss/coday/pull/1223))

### ❤️ Thank You

- Alex @alex-whoz

## 0.244.0 (2026-08-06)

### 🚀 Features

- #1189 prompts as files ([#1191](https://github.com/whoz-oss/coday/pull/1191), [#1189](https://github.com/whoz-oss/coday/issues/1189))
- #1174 check AgentOS JAR availability and probe download chain ([#1210](https://github.com/whoz-oss/coday/pull/1210), [#1174](https://github.com/whoz-oss/coday/issues/1174), [#1206](https://github.com/whoz-oss/coday/issues/1206), [#1207](https://github.com/whoz-oss/coday/issues/1207))

### 🩹 Fixes

- git.yaml missing closing braces on NAMESPACE_CONFIG_PATH token ([#1222](https://github.com/whoz-oss/coday/pull/1222))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.243.0 (2026-08-06)

### 🚀 Features

- context tube ([7266d9ec](https://github.com/whoz-oss/coday/commit/7266d9ec))
- context gauge ([1bcd9b66](https://github.com/whoz-oss/coday/commit/1bcd9b66))

### 🩹 Fixes

- set Github MCP version and fix Coday agents ([19aa86f9](https://github.com/whoz-oss/coday/commit/19aa86f9))
- set Github MCP version and fix Coday agents ([#1221](https://github.com/whoz-oss/coday/pull/1221))

### ❤️ Thank You

- Alex @alex-whoz
- Romain Petit

## 0.242.0 (2026-08-06)

### 🚀 Features

- make desktop apps use the current version of the build ([#1220](https://github.com/whoz-oss/coday/pull/1220))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.241.1 (2026-08-06)

### 🩹 Fixes

- add missing chat-message.utils module ([#1216](https://github.com/whoz-oss/coday/issues/1216))
- add missing chat-message.utils module ([#1219](https://github.com/whoz-oss/coday/pull/1219))

### ❤️ Thank You

- Romain Petit

## 0.241.0 (2026-08-05)

### 🚀 Features

- display tool call details in chat messages ([8a72bb36](https://github.com/whoz-oss/coday/commit/8a72bb36))
- display tool call details in chat messages - rebase collapsed error messages ([d288b24c](https://github.com/whoz-oss/coday/commit/d288b24c))
- display tool call details in chat messages ([#1216](https://github.com/whoz-oss/coday/pull/1216))

### ❤️ Thank You

- Romain Petit

## 0.240.0 (2026-08-05)

### 🚀 Features

- collapse long error messages in chat ([c5031db0](https://github.com/whoz-oss/coday/commit/c5031db0))
- collapse long error messages in chat ([#1215](https://github.com/whoz-oss/coday/pull/1215))

### ❤️ Thank You

- Romain Petit

## 0.239.1 (2026-08-04)

### 🩹 Fixes

- wz-32986 implement endpoint removing access for user from user groups and namespaces ([fa307c64](https://github.com/whoz-oss/coday/commit/fa307c64))
- wz-32986 Scope deletion to namespace ([490270ab](https://github.com/whoz-oss/coday/commit/490270ab))
- wz-32986 update api schema ([2b50534a](https://github.com/whoz-oss/coday/commit/2b50534a))
- wz-32986 revoke namespace access using user externalId ([8bd07651](https://github.com/whoz-oss/coday/commit/8bd07651))
- wz-32986 code review ([b3ffbaf4](https://github.com/whoz-oss/coday/commit/b3ffbaf4))
- wz-32986 fix tests ([be10a836](https://github.com/whoz-oss/coday/commit/be10a836))
- wz-32986 implement endpoint removing access for user from user groups and namespaces ([#1186](https://github.com/whoz-oss/coday/pull/1186))

### ❤️ Thank You

- alan @AlanMenantWhoz
- mbarroux @mickael-barroux-whoz
- Mickaël Barroux @mickael-barroux-whoz

## 0.239.0 (2026-08-04)

### 🚀 Features

- #1130 OAuth 2.1 interactive flow in AuthService ([#1137](https://github.com/whoz-oss/coday/pull/1137), [#1130](https://github.com/whoz-oss/coday/issues/1130), [#1114](https://github.com/whoz-oss/coday/issues/1114), [#1097](https://github.com/whoz-oss/coday/issues/1097))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.238.1 (2026-08-04)

### 🩹 Fixes

- rollback agentos bundling attepmpt ([#1206](https://github.com/whoz-oss/coday/pull/1206))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.238.0 (2026-08-04)

### 🚀 Features

- agentos auto download approach ([#1197](https://github.com/whoz-oss/coday/pull/1197))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.237.1 (2026-08-03)

### 🩹 Fixes

- issue 1174 bundle agentos with right start port ([#1196](https://github.com/whoz-oss/coday/pull/1196))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.237.0 (2026-08-03)

### 🚀 Features

- #1174 bundle AgentOS JAR in coday-server npm package ([#1177](https://github.com/whoz-oss/coday/pull/1177), [#1174](https://github.com/whoz-oss/coday/issues/1174))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.236.0 (2026-08-03)

### 🚀 Features

- #1011 case sharing — batch share + list users endpoints ([#1142](https://github.com/whoz-oss/coday/pull/1142), [#1011](https://github.com/whoz-oss/coday/issues/1011))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.235.0 (2026-08-03)

### 🚀 Features

- #1095 AuthSetting, AuthService + frontend ([#1114](https://github.com/whoz-oss/coday/pull/1114), [#1095](https://github.com/whoz-oss/coday/issues/1095), [#1139](https://github.com/whoz-oss/coday/issues/1139))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.234.0 (2026-08-03)

### 🚀 Features

- portable paths in filesystem IntegrationConfig via {{NAMESPACE_CONFIG_PATH}} token ([#1182](https://github.com/whoz-oss/coday/pull/1182))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.233.1 (2026-08-03)

### 🚀 Features

- regen openapi with runconfig ([#1193](https://github.com/whoz-oss/coday/pull/1193))

### 🩹 Fixes

- agentos filesystem agent docs resolution and mandatoryDocs/docs split ([#1183](https://github.com/whoz-oss/coday/pull/1183))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.233.0 (2026-08-03)

### 🚀 Features

- wz-33057 ScheduledPrompt CRUD & Execution Trigger ([#1062](https://github.com/whoz-oss/coday/pull/1062))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.232.1 (2026-08-02)

### 🩹 Fixes

- rollback default sonnet version to 4.6 ([#1194](https://github.com/whoz-oss/coday/pull/1194))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.232.0 (2026-08-01)

### 🚀 Features

- #1187 Add shared composer autocomplete service with agent mentions ([#1190](https://github.com/whoz-oss/coday/pull/1190), [#1187](https://github.com/whoz-oss/coday/issues/1187))

### ❤️ Thank You

- Benjamin VALDES @benjamin-valdes-whoz

## 0.231.1 (2026-07-29)

### 🩹 Fixes

- #1179 Scope agentos-ui themes and dark mode styles ([#1179](https://github.com/whoz-oss/coday/issues/1179))
- #1179 Scope agentos-ui themes and dark mode styles ([#1180](https://github.com/whoz-oss/coday/pull/1180), [#1179](https://github.com/whoz-oss/coday/issues/1179))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.231.0 (2026-07-29)

### 🚀 Features

- #1095 FieldEncryptor and Credential backend ([#1139](https://github.com/whoz-oss/coday/pull/1139), [#1095](https://github.com/whoz-oss/coday/issues/1095), [#1119](https://github.com/whoz-oss/coday/issues/1119))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.230.0 (2026-07-29)

### 🚀 Features

- make exchange agent tools configurable by env ([#1171](https://github.com/whoz-oss/coday/pull/1171))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 0.229.0 (2026-07-28)

### 🚀 Features

- rename a case from the drawer row actions ([#1170](https://github.com/whoz-oss/coday/pull/1170), [#1166](https://github.com/whoz-oss/coday/issues/1166))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 0.228.0 (2026-07-28)

### 🚀 Features

- wz-33579: add logs when file manipulation fail ([#1173](https://github.com/whoz-oss/coday/pull/1173))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.227.1 (2026-07-28)

### 🩹 Fixes

- cover reasoning effort constraint for openai ([c1407b9e](https://github.com/whoz-oss/coday/commit/c1407b9e))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.227.0 (2026-07-28)

### 🚀 Features

- #1023 Add new theme ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 Add new theme (color) ([#1023](https://github.com/whoz-oss/coday/issues/1023))

### 🩹 Fixes

- #1023 Replace case chat header buttons with design-system icon buttons ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 Test theme service ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 remove french comments ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 remove french comments ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 Align mobile case chat messages to the right ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 Reorganize shell sidebar top bar layout ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 Reorganize shell sidebar top bar layout ([#1023](https://github.com/whoz-oss/coday/issues/1023))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz

## 0.226.0 (2026-07-28)

### 🚀 Features

- wz-33587: improve readability of code ([#1169](https://github.com/whoz-oss/coday/pull/1169))

### 🩹 Fixes

- #1160 improve scripts ([#1160](https://github.com/whoz-oss/coday/issues/1160))
- #1160 improve scripts ([#1165](https://github.com/whoz-oss/coday/pull/1165), [#1160](https://github.com/whoz-oss/coday/issues/1160))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz
- Thomas MARTIN @thomasmartin-whoz

## 0.225.0 (2026-07-24)

### 🚀 Features

- wz-33597 improve confirmation detection ([96de772d](https://github.com/whoz-oss/coday/commit/96de772d))
- wz-33597 improve confirmation detection ([#1164](https://github.com/whoz-oss/coday/pull/1164))

### ❤️ Thank You

- Thibault Drillien @thibault-drillien-whoz

## 0.224.3 (2026-07-23)

### 🩹 Fixes

- #1160 Prevent corrupted thread YAML round-trips ([#1160](https://github.com/whoz-oss/coday/issues/1160))
- #1160 repair scripts ([#1160](https://github.com/whoz-oss/coday/issues/1160))
- #1160 doc scripts ([#1160](https://github.com/whoz-oss/coday/issues/1160))
- #1160 Prevent corrupted thread YAML round-trips ([#1161](https://github.com/whoz-oss/coday/pull/1161), [#1160](https://github.com/whoz-oss/coday/issues/1160))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.224.2 (2026-07-23)

### 🩹 Fixes

- wz-33213 prompt findEffective does not enforce user-group access control ([#1162](https://github.com/whoz-oss/coday/pull/1162))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.224.1 (2026-07-23)

### 🩹 Fixes

- wz-33587: fix last message mapping on ([#1163](https://github.com/whoz-oss/coday/pull/1163))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.224.0 (2026-07-23)

### 🚀 Features

- wz-33579: update README of sdk to mention API endpoints ([#1159](https://github.com/whoz-oss/coday/pull/1159))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.223.1 (2026-07-23)

### 🚀 Features

- **wz-33656:** improve intention generation ([bcedf6fe](https://github.com/whoz-oss/coday/commit/bcedf6fe))
- **wz-33656:** improve intention generation ([#1158](https://github.com/whoz-oss/coday/pull/1158))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 0.223.0 (2026-07-22)

### 🚀 Features

- wz-33579: exchange API definition into SDK ([#1157](https://github.com/whoz-oss/coday/pull/1157))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.222.1 (2026-07-22)

### 🩹 Fixes

- wz-32890 add copy button on chat messages and preserve text sele… ([#1156](https://github.com/whoz-oss/coday/pull/1156))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.222.0 (2026-07-22)

### 🚀 Features

- readDocument tool reading .docx as Markdown with embedded images ([#1153](https://github.com/whoz-oss/coday/pull/1153), [#1148](https://github.com/whoz-oss/coday/issues/1148), [#1151](https://github.com/whoz-oss/coday/issues/1151))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 0.221.0 (2026-07-21)

### 🚀 Features

- #1019 Agentos UserGroup UI + admin Users & Groups console ([#1107](https://github.com/whoz-oss/coday/pull/1107), [#1019](https://github.com/whoz-oss/coday/issues/1019))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 0.220.0 (2026-07-21)

### 🚀 Features

- readSpreadsheet file tool reading xlsx sheets as CSV text ([#1151](https://github.com/whoz-oss/coday/pull/1151), [#1148](https://github.com/whoz-oss/coday/issues/1148))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 0.219.1 (2026-07-21)

### 🩹 Fixes

- tolerate a null ChatResponse.getResult() in CompressingChatClient ([#1154](https://github.com/whoz-oss/coday/pull/1154), [#1115](https://github.com/whoz-oss/coday/issues/1115))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 0.219.0 (2026-07-21)

### 🚀 Features

- readAsImage tool to let agents read images, PDFs and PPTX visually ([#1148](https://github.com/whoz-oss/coday/pull/1148))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 0.218.0 (2026-07-20)

### 🚀 Features

- chat composer file attachments (drag & drop, + button, exchange upload) ([#1152](https://github.com/whoz-oss/coday/pull/1152))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 0.217.1 (2026-07-17)

### 🩹 Fixes

- #1023 Preserve namespace when navigating home ([#1023](https://github.com/whoz-oss/coday/issues/1023))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz

## 0.217.0 (2026-07-17)

### 🚀 Features

- wz-32968 agent prompts ([#1146](https://github.com/whoz-oss/coday/pull/1146))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.216.1 (2026-07-16)

### 🩹 Fixes

- agent name resolution uses exact match instead of substring contains ([#1147](https://github.com/whoz-oss/coday/pull/1147))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.216.0 (2026-07-16)

### 🚀 Features

- filesystem IntegrationConfig support and dead plugin cleanup ([#1125](https://github.com/whoz-oss/coday/pull/1125))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.215.0 (2026-07-16)

### 🚀 Features

- #1130 add questionType discriminant to QuestionEvent ([#1131](https://github.com/whoz-oss/coday/pull/1131), [#1130](https://github.com/whoz-oss/coday/issues/1130))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.214.3 (2026-07-15)

### 🚀 Features

- **wz-33039:** implement a compression mechanism en UUID and ObjectId ([cef48bdb](https://github.com/whoz-oss/coday/commit/cef48bdb))
- **wz-33039:** change in a IdCompressorService.kt and fix tests ([81b893c2](https://github.com/whoz-oss/coday/commit/81b893c2))
- **wz-33039:** fix test ([89306f20](https://github.com/whoz-oss/coday/commit/89306f20))
- **wz-33039:** openapi ([a0fbdbc4](https://github.com/whoz-oss/coday/commit/a0fbdbc4))
- **wz-33039:** rework the logic to have the compression at the chat client level ([f9a1528b](https://github.com/whoz-oss/coday/commit/f9a1528b))
- **wz-33039:** rework the logic to have the compression chat client be considered as a chat client ([c5d4371b](https://github.com/whoz-oss/coday/commit/c5d4371b))
- **wz-33039:** final changes ([a21a5b65](https://github.com/whoz-oss/coday/commit/a21a5b65))
- **wz-33039:** tests changes ([254d6bab](https://github.com/whoz-oss/coday/commit/254d6bab))
- **wz-33039:** implement a compression mechanism en UUID and ObjectId ([#1115](https://github.com/whoz-oss/coday/pull/1115))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 0.214.2 (2026-07-15)

### 🩹 Fixes

- resolve integration type descriptor ([#1143](https://github.com/whoz-oss/coday/pull/1143))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.214.1 (2026-07-14)

### 🩹 Fixes

- openapi property order ([#1138](https://github.com/whoz-oss/coday/pull/1138))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.214.0 (2026-07-14)

### 🚀 Features

- #1014 AgentOS case management (soft-delete + star/favorite + related-only listing) ([#1084](https://github.com/whoz-oss/coday/pull/1084), [#1014](https://github.com/whoz-oss/coday/issues/1014), [#1081](https://github.com/whoz-oss/coday/issues/1081), [#1010](https://github.com/whoz-oss/coday/issues/1010))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz
- vincent.audibert

## 0.213.0 (2026-07-13)

### 🚀 Features

- #1018 add MCP_HTTP tool provider for remote MCP servers ([#1119](https://github.com/whoz-oss/coday/pull/1119), [#1018](https://github.com/whoz-oss/coday/issues/1018), [#1095](https://github.com/whoz-oss/coday/issues/1095), [#1096](https://github.com/whoz-oss/coday/issues/1096), [#1097](https://github.com/whoz-oss/coday/issues/1097))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.212.0 (2026-07-13)

### 🚀 Features

- case & namespace file exchange (frontend) ([#1076](https://github.com/whoz-oss/coday/pull/1076))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz
- vincent.audibert

## 0.211.1 (2026-07-13)

### 🩹 Fixes

- handle user load and MCP_STDIO env UI differently ([#1129](https://github.com/whoz-oss/coday/pull/1129))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.211.0 (2026-07-13)

### 🚀 Features

- collapsable sidebar drawer with hover chevron and floating menu button ([#1128](https://github.com/whoz-oss/coday/pull/1128), [#1127](https://github.com/whoz-oss/coday/issues/1127))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.210.0 (2026-07-13)

### 🚀 Features

- replace Coday label with inline namespace picker in sidebar, fix isAdmin on first load ([#1127](https://github.com/whoz-oss/coday/pull/1127))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.209.0 (2026-07-10)

### 🚀 Features

- wz-33118 use real agentId into events ([c10f2617](https://github.com/whoz-oss/coday/commit/c10f2617))
- wz-33118 use real agentId into events ([#1123](https://github.com/whoz-oss/coday/pull/1123))

### ❤️ Thank You

- Thibault Drillien @thibault-drillien-whoz

## 0.208.4 (2026-07-10)

### 🩹 Fixes

- openapi regen ([#1124](https://github.com/whoz-oss/coday/pull/1124))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.208.3 (2026-07-09)

### 🩹 Fixes

- #33235 platform integrations always read-only on namespace page ([#1120](https://github.com/whoz-oss/coday/pull/1120), [#33235](https://github.com/whoz-oss/coday/issues/33235))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.208.2 (2026-07-09)

### 🩹 Fixes

- #33273 case search flattens tree and matches on id ([#1117](https://github.com/whoz-oss/coday/pull/1117), [#33273](https://github.com/whoz-oss/coday/issues/33273))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.208.1 (2026-07-08)

### 🩹 Fixes

- wz-32749: fix nullable namespaceId in GroupsByExternalIdsRequest ([#1113](https://github.com/whoz-oss/coday/pull/1113))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.208.0 (2026-07-08)

### 🚀 Features

- #1013 filesystem agent document injection ([#1089](https://github.com/whoz-oss/coday/pull/1089), [#1013](https://github.com/whoz-oss/coday/issues/1013), [#1054](https://github.com/whoz-oss/coday/issues/1054))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.207.2 (2026-07-08)

### 🩹 Fixes

- build angular post-merge ([#1112](https://github.com/whoz-oss/coday/pull/1112))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.207.1 (2026-07-08)

### 🩹 Fixes

- #33235 platform-level entities visible and read-only in namespace views ([#1110](https://github.com/whoz-oss/coday/pull/1110), [#33235](https://github.com/whoz-oss/coday/issues/33235))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.207.0 (2026-07-08)

### 🚀 Features

- case & namespace file exchange (backend) ([#1075](https://github.com/whoz-oss/coday/pull/1075))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz
- selim
- selim-bensenouci-ep-whoz
- vincent.audibert

## 0.206.0 (2026-07-08)

### 🚀 Features

- wz-32968 prompt call ([#1092](https://github.com/whoz-oss/coday/pull/1092))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.205.0 (2026-07-08)

### 🚀 Features

- #1023 add reusable action card for namespace items ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 add reusable action card for namespace items ([#1109](https://github.com/whoz-oss/coday/pull/1109), [#1023](https://github.com/whoz-oss/coday/issues/1023))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.204.3 (2026-07-08)

### 🩹 Fixes

- navigate back to home from namespace list ([#1108](https://github.com/whoz-oss/coday/pull/1108))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.204.2 (2026-07-07)

### 🩹 Fixes

- #31851 platform agents require explicit DEPLOYED_TO relation ([#1101](https://github.com/whoz-oss/coday/pull/1101), [#31851](https://github.com/whoz-oss/coday/issues/31851))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.204.1 (2026-07-07)

### 🩹 Fixes

- add maven-publish configuration to agentos-mcp-plugin ([#1106](https://github.com/whoz-oss/coday/pull/1106))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.204.0 (2026-07-07)

### 🚀 Features

- wz-31502 define verbosity guideline for agents ([594becbb](https://github.com/whoz-oss/coday/commit/594becbb))
- wz-31502 rewrite verbosity guideline ([f10ee206](https://github.com/whoz-oss/coday/commit/f10ee206))
- #wz-31170 add agentos-mcp-plugin with MCP stdio transport support ([#815](https://github.com/whoz-oss/coday/pull/815))
- wz-31502 define verbosity guideline for agents ([#1100](https://github.com/whoz-oss/coday/pull/1100))

### ❤️ Thank You

- cetautomatix-coday
- m1
- Thibault Drillien @thibault-drillien-whoz
- vincent.audibert

## 0.203.1 (2026-07-07)

### 🩹 Fixes

- #1023 migrate case drawer to signal inputs and preserve auto-expanded ancestors ([#1023](https://github.com/whoz-oss/coday/issues/1023))
- #1023 migrate case drawer to signal inputs and preserve auto-exp… ([#1105](https://github.com/whoz-oss/coday/pull/1105), [#1023](https://github.com/whoz-oss/coday/issues/1023))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.203.0 (2026-07-07)

### 🚀 Features

- wz-32749: migrate controllers to delegation + api interfaces into SDK ([#1090](https://github.com/whoz-oss/coday/pull/1090))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.202.0 (2026-07-07)

### 🚀 Features

- #1023 replace cases drawer routing with home sidebar navigation ([#1023](https://github.com/whoz-oss/coday/issues/1023))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz

## 0.201.1 (2026-07-07)

### 🩹 Fixes

- #1098 bugfix ExcelJS import ([#1098](https://github.com/whoz-oss/coday/issues/1098))
- #1098 bugfix ExcelJS import ([#1099](https://github.com/whoz-oss/coday/pull/1099), [#1098](https://github.com/whoz-oss/coday/issues/1098))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.201.0 (2026-07-05)

### 🚀 Features

- #1010 auto-name cases ([#1083](https://github.com/whoz-oss/coday/pull/1083), [#1010](https://github.com/whoz-oss/coday/issues/1010))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.200.0 (2026-07-04)

### 🚀 Features

- wz-32950 Prompt entity CRUD ([#1070](https://github.com/whoz-oss/coday/pull/1070))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz
- thomas.martin @thomasmartin-whoz

## 0.199.0 (2026-07-03)

### 🚀 Features

- read subAgents on file-stored agents ([#1087](https://github.com/whoz-oss/coday/pull/1087))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.198.0 (2026-07-03)

### 🚀 Features

- wz-32509 define gender neutral into prompt guidelines ([b28d978c](https://github.com/whoz-oss/coday/commit/b28d978c))
- wz-32509 define gender neutral into prompt guidelines ([#1085](https://github.com/whoz-oss/coday/pull/1085))

### ❤️ Thank You

- Thibault Drillien @thibault-drillien-whoz

## 0.197.0 (2026-07-03)

### 🚀 Features

- wz-33102 add awareness of available agents (decide whether to hand off) ([f5af7138](https://github.com/whoz-oss/coday/commit/f5af7138))
- wz-33102 fix MR returns ([8f23099a](https://github.com/whoz-oss/coday/commit/8f23099a))
- wz-33102 add awareness of available agents (decide whether to h… ([#1078](https://github.com/whoz-oss/coday/pull/1078))

### ❤️ Thank You

- Thibault Drillien @thibault-drillien-whoz

## 0.196.1 (2026-07-03)

### 🩹 Fixes

- prevent thread data loss on tab close + server shutdown ([c8a3ffbb](https://github.com/whoz-oss/coday/commit/c8a3ffbb))
- prevent thread data loss on tab close + server shutdown ([#1086](https://github.com/whoz-oss/coday/pull/1086))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.196.0 (2026-07-03)

### 🚀 Features

- agent delegation via sub-cases ([#1051](https://github.com/whoz-oss/coday/pull/1051))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.195.0 (2026-07-03)

### 🚀 Features

- #31851 platform-level AiProvider and AiModel ([#1064](https://github.com/whoz-oss/coday/pull/1064), [#31851](https://github.com/whoz-oss/coday/issues/31851))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.194.1 (2026-07-02)

### 🩹 Fixes

- wz-33145 cancel eviction watcher coroutine on idle eviction to p… ([#1079](https://github.com/whoz-oss/coday/pull/1079))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.194.0 (2026-07-01)

### 🚀 Features

- add platform level for AgentConfig.namespaceId ([#1056](https://github.com/whoz-oss/coday/pull/1056))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.193.0 (2026-07-01)

### 🚀 Features

- user preference for ENTER key behavior in the chat composer ([#1077](https://github.com/whoz-oss/coday/pull/1077), [#1016](https://github.com/whoz-oss/coday/issues/1016))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 0.192.0 (2026-06-30)

### 🚀 Features

- #1009 add dark mode to AgentOS UI ([#1066](https://github.com/whoz-oss/coday/pull/1066), [#1009](https://github.com/whoz-oss/coday/issues/1009))

### ❤️ Thank You

- selim
- selim-bensenouci-ep-whoz

## 0.191.0 (2026-06-30)

### 🚀 Features

- wz-32804: clear conf for agentos datadog custom metrics ([#1074](https://github.com/whoz-oss/coday/pull/1074))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.190.3 (2026-06-30)

### 🩹 Fixes

- #1067 switch Anthropic completions to streaming for large token limits ([#1067](https://github.com/whoz-oss/coday/issues/1067))
- #1067 switch Anthropic completions to streaming for large token … ([#1072](https://github.com/whoz-oss/coday/pull/1072), [#1067](https://github.com/whoz-oss/coday/issues/1067))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.190.2 (2026-06-30)

### 🩹 Fixes

- prevent thread loss on Ctrl+C by saving before MCP cleanup ([4cb204c6](https://github.com/whoz-oss/coday/commit/4cb204c6))
- prevent thread loss on Ctrl+C by saving before MCP cleanup ([#1071](https://github.com/whoz-oss/coday/pull/1071))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.190.1 (2026-06-29)

### 🩹 Fixes

- suppress Neo4j ClientNotification warnings in logs ([#1065](https://github.com/whoz-oss/coday/pull/1065))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.190.0 (2026-06-26)

### 🚀 Features

- #31851 add platform-level scope to IntegrationConfig ([#1006](https://github.com/whoz-oss/coday/pull/1006), [#31851](https://github.com/whoz-oss/coday/issues/31851))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.189.1 (2026-06-25)

### 🩹 Fixes

- #1057 improve ripgrep error logging and Windows PATH support ([#1058](https://github.com/whoz-oss/coday/pull/1058), [#1057](https://github.com/whoz-oss/coday/issues/1057))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.189.0 (2026-06-24)

### 🚀 Features

- wz-32484 unify confirmationMode into single getConfirmationMode() entry point ([#1031](https://github.com/whoz-oss/coday/pull/1031))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.188.0 (2026-06-24)

### 🚀 Features

- WZ-31851 prepare permission platform level ([#1036](https://github.com/whoz-oss/coday/pull/1036))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.187.2 (2026-06-23)

### 🩹 Fixes

- #WZ-31424 Add missing indices ([#1046](https://github.com/whoz-oss/coday/pull/1046))

### ❤️ Thank You

- AlanMenantWhoz @AlanMenantWhoz
- thomas.martin @thomasmartin-whoz

## 0.187.1 (2026-06-23)

### 🩹 Fixes

- #WZ-31424 Improve performances on user group update ([3e1d99ed](https://github.com/whoz-oss/coday/commit/3e1d99ed))
- #WZ-31424 Improve performances on user group update ([#1047](https://github.com/whoz-oss/coday/pull/1047))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.187.0 (2026-06-23)

### 🚀 Features

- #WZ-32858 evict idle CaseRuntime when no SSE subscribers ([#1039](https://github.com/whoz-oss/coday/pull/1039))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.186.0 (2026-06-23)

### 🚀 Features

- wz-32804: datadog custom metrics on tool calls ([#1040](https://github.com/whoz-oss/coday/pull/1040))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.185.0 (2026-06-23)

### 🚀 Features

- #32839 #32841 improve redirect tool description for no-agent and relevance cases ([#1038](https://github.com/whoz-oss/coday/pull/1038), [#32839](https://github.com/whoz-oss/coday/issues/32839), [#32841](https://github.com/whoz-oss/coday/issues/32841))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.184.0 (2026-06-22)

### 🚀 Features

- **ci:** add hotfix/* branch support to validate and release workflows ([174e325e](https://github.com/whoz-oss/coday/commit/174e325e))
- **ci:** add hotfix/* branch support to validate and release workflows ([#1043](https://github.com/whoz-oss/coday/pull/1043))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.183.4 (2026-06-18)

### 🩹 Fixes

- wz-32642 use max character count to filter ToolResponse in context ([#1035](https://github.com/whoz-oss/coday/pull/1035))

### ❤️ Thank You

- adrien-ogor-whoz

## 0.183.3 (2026-06-18)

### 🩹 Fixes

- wz-32810 clarify what FindXXX tools do in intention ([3ec1c28f](https://github.com/whoz-oss/coday/commit/3ec1c28f))
- wz-32810 clarify what FindXXX tools do in intention ([#1034](https://github.com/whoz-oss/coday/pull/1034))

### ❤️ Thank You

- Ivan Sfeir @ivan-sfeir-whoz
- IvanSfeir @ivan-sfeir-whoz

## 0.183.2 (2026-06-18)

### 🩹 Fixes

- WZ-32794 include link to created object in agent final response ([6a882308](https://github.com/whoz-oss/coday/commit/6a882308))
- WZ-32794 include link to created object in agent final response ([#1033](https://github.com/whoz-oss/coday/pull/1033))

### ❤️ Thank You

- Alex @alex-whoz

## 0.183.1 (2026-06-17)

### 🩹 Fixes

- wz-32561 add force stop intention to avoid execution hallucination ([#1029](https://github.com/whoz-oss/coday/pull/1029))

### ❤️ Thank You

- adrien-ogor-whoz

## 0.183.0 (2026-06-17)

### 🚀 Features

- admin users bypass DEPLOYED_TO filtering for agent access ([#984](https://github.com/whoz-oss/coday/pull/984))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.182.0 (2026-06-17)

### 🚀 Features

- #WZ-32677 use textarea for namespace description field ([#1005](https://github.com/whoz-oss/coday/pull/1005))

### 🩹 Fixes

- wz-31546 enrich AgentRunningEvent with llmProvider and llmModel ([#1007](https://github.com/whoz-oss/coday/pull/1007))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz
- vincent-audibert-whoz

## 0.181.0 (2026-06-16)

### 🚀 Features

- #WZ-31935 enable agent config runtime filter ([#992](https://github.com/whoz-oss/coday/pull/992))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.180.2 (2026-06-12)

### 🚀 Features

- **agentos:** add ollama ai provider to allow offline tests #32370 ([#1003](https://github.com/whoz-oss/coday/pull/1003), [#32370](https://github.com/whoz-oss/coday/issues/32370))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.180.1 (2026-06-12)

### 🚀 Features

- **wz-32370:** save intermediate steps parameter generation results ([#988](https://github.com/whoz-oss/coday/pull/988))

### ❤️ Thank You

- vincent.couturier @vincent-couturier-whoz
- Yannick Bridé @yannick-bride-whoz

## 0.180.0 (2026-06-11)

### 🚀 Features

- wz-31566 Add dynamic namespace description via integration plugin ([#999](https://github.com/whoz-oss/coday/pull/999))

### ❤️ Thank You

- adrien-ogor-whoz

## 0.179.0 (2026-06-11)

### 🚀 Features

- wz-31856: Store and get feedbacks on events ([#1000](https://github.com/whoz-oss/coday/pull/1000))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.178.0 (2026-06-10)

### 🚀 Features

- update groups-by-external-ids endpoint to accept optional namespaceId ([03765ef2](https://github.com/whoz-oss/coday/commit/03765ef2))
- updated openapi spec & applied PR review recommendations (Vincent A.) ([272c1e45](https://github.com/whoz-oss/coday/commit/272c1e45))
- update groups-by-external-ids endpoint to accept optional namespaceId ([#1001](https://github.com/whoz-oss/coday/pull/1001))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.177.0 (2026-06-10)

### 🚀 Features

- #995 add Excel integration tools to agent toolbox ([#995](https://github.com/whoz-oss/coday/issues/995))
- #995 replace xlsx with exceljs for Excel tool ([#995](https://github.com/whoz-oss/coday/issues/995))
- #995 remove excel integration from agent package ([#995](https://github.com/whoz-oss/coday/issues/995))
- #995 replace xlsx with exceljs and remove agent excel dependency ([#995](https://github.com/whoz-oss/coday/issues/995))
- #995 add Excel integration tools to agent toolbox ([#996](https://github.com/whoz-oss/coday/pull/996), [#995](https://github.com/whoz-oss/coday/issues/995))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.176.2 (2026-06-10)

### 🩹 Fixes

- **agentos:** repetition detection scoped to current turn only ([1504d20a](https://github.com/whoz-oss/coday/commit/1504d20a))
- **agentos:** repetition detection scoped to current turn only ([#998](https://github.com/whoz-oss/coday/pull/998))

### ❤️ Thank You

- Alex @alex-whoz

## 0.176.1 (2026-06-10)

### 🩹 Fixes

- refine agent name extraction regex to cover a corner case ([#1002](https://github.com/whoz-oss/coday/pull/1002))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.176.0 (2026-06-10)

### 🚀 Features

- #WZ-31935 add enabled field to AgentConfig and honor enabledOnl… ([#909](https://github.com/whoz-oss/coday/pull/909))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.175.0 (2026-06-09)

### 🚀 Features

- #WZ-32424 enrich redirect tool description with agent integrations and exclude calling agent ([#991](https://github.com/whoz-oss/coday/pull/991))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.174.2 (2026-06-09)

### 🚀 Features

- **wz-32516:** focus intention a bit more towards the session context ([5d14b539](https://github.com/whoz-oss/coday/commit/5d14b539))
- **wz-32516:** adjust sentence ([dc9b217d](https://github.com/whoz-oss/coday/commit/dc9b217d))
- **wz-32516:** focus intention a bit more towards the session context ([#997](https://github.com/whoz-oss/coday/pull/997))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 0.174.1 (2026-06-09)

### 🩹 Fixes

- wz-32496 streamline analyzeConfirmation prompt ([#993](https://github.com/whoz-oss/coday/pull/993))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 0.174.0 (2026-06-09)

### 🚀 Features

- persist case-chat debug toggle in localStorage ([#994](https://github.com/whoz-oss/coday/pull/994))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.173.20 (2026-06-09)

### 🩹 Fixes

- #WZ-32236 remove mandatory apiKey validation in ChatModelFactory ([#973](https://github.com/whoz-oss/coday/pull/973))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.173.19 (2026-06-08)

### 🩹 Fixes

- **agentos:** improve error handling in case of maxTokens response from llm #32496 ([#990](https://github.com/whoz-oss/coday/pull/990), [#32496](https://github.com/whoz-oss/coday/issues/32496))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.173.18 (2026-06-08)

### 🩹 Fixes

- #WZ-32491 force-stop loop on second repetition warning ([#979](https://github.com/whoz-oss/coday/pull/979))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.173.17 (2026-06-08)

### 🩹 Fixes

- wz-32496 prevent formulateQuestion past-tense + drop sanitizeQuestion take(300) ([#987](https://github.com/whoz-oss/coday/pull/987))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 0.173.16 (2026-06-08)

### 🩹 Fixes

- restore matrix strategy for jvm publish to avoid github packages 409 conflicts ([ca18112b](https://github.com/whoz-oss/coday/commit/ca18112b))
- restore matrix strategy for jvm publish to avoid github packages 409 conflicts ([#989](https://github.com/whoz-oss/coday/pull/989))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.173.15 (2026-06-08)

### 🩹 Fixes

- release summary job ([46734fb6](https://github.com/whoz-oss/coday/commit/46734fb6))
- release summary job ([#986](https://github.com/whoz-oss/coday/pull/986))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.173.14 (2026-06-08)

### 🩹 Fixes

- #WZ-32500 dedicated LLM language detection to prevent language contamination ([#985](https://github.com/whoz-oss/coday/pull/985))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.173.13 (2026-06-08)

### 🩹 Fixes

- #WZ-32024 prevent `@CreatedBy` from being overridden on updates ([#983](https://github.com/whoz-oss/coday/pull/983))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.173.12 (2026-06-08)

### 🩹 Fixes

- wz-32443 update intention prompt to avoid technical details ([#980](https://github.com/whoz-oss/coday/pull/980))

### ❤️ Thank You

- adrien-ogor-whoz

## 0.173.11 (2026-06-08)

### 🩹 Fixes

- #942 anchor scheduler nextRun to startTimestamp phase ([#942](https://github.com/whoz-oss/coday/issues/942))
- #942 anchor scheduler nextRun to startTimestamp phase ([#974](https://github.com/whoz-oss/coday/pull/974), [#942](https://github.com/whoz-oss/coday/issues/942))

### ❤️ Thank You

- David Palita

## 0.173.10 (2026-06-08)

### 🚀 Features

- improve release CI pipeline ([#982](https://github.com/whoz-oss/coday/pull/982), [#981](https://github.com/whoz-oss/coday/issues/981))

### 🩹 Fixes

- improve release CI pipeline ([1ec3ec02](https://github.com/whoz-oss/coday/commit/1ec3ec02))
- revert unwanted changes ([0955a7d0](https://github.com/whoz-oss/coday/commit/0955a7d0))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.173.9 (2026-06-05)

### 🩹 Fixes

- remove redundant build dependsOn from JVM nx-release-publish no-op target ([2a23cb15](https://github.com/whoz-oss/coday/commit/2a23cb15))
- remove redundant build dependsOn from JVM nx-release-publish no-op target ([#977](https://github.com/whoz-oss/coday/pull/977))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.173.8 (2026-06-05)

### 🚀 Features

- **agentos:** inject tool guidance in shouldConfirm prompt ([#32284](https://github.com/whoz-oss/coday/pull/32284), [#945](https://github.com/whoz-oss/coday/pull/945), [#943](https://github.com/whoz-oss/coday/issues/943), [#939](https://github.com/whoz-oss/coday/issues/939), [#5076](https://github.com/whoz-oss/coday/issues/5076))

### ❤️ Thank You

- selim-bensenouci-ep-whoz
- vincent.couturier @vincent-couturier-whoz

## 0.173.7 (2026-06-05)

### 🩹 Fixes

- #WZ-32024 expose createdBy/updatedBy/createdOn/updatedOn in Agen… ([#946](https://github.com/whoz-oss/coday/pull/946))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.173.6 (2026-06-05)

### 🩹 Fixes

- #WZ-32472 Fail Intention Generation if the LLM produces two tools in one pass ([5109aa15](https://github.com/whoz-oss/coday/commit/5109aa15))
- #WZ-32472 Fail Intention Generation if the LLM produces two tool… ([#976](https://github.com/whoz-oss/coday/pull/976))

### ❤️ Thank You

- Benoit Averty @BenoitAvertyWhoz
- BenoitAvertyWhoz @BenoitAvertyWhoz

## 0.173.5 (2026-06-04)

### 🚀 Features

- **wz-32291:** improve answer so it doesn't greet to often ([67d51247](https://github.com/whoz-oss/coday/commit/67d51247))
- **wz-32291:** improve answer so it doesn't greet to often ([#975](https://github.com/whoz-oss/coday/pull/975))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 0.173.4 (2026-06-04)

### 🩹 Fixes

- #WZ-32428 Avoid the LLM lying to the user in case of intention generation failure ([d29e7db0](https://github.com/whoz-oss/coday/commit/d29e7db0))
- #WZ-32428 Avoid the LLM lying to the user in case of intention g… ([#972](https://github.com/whoz-oss/coday/pull/972))

### ❤️ Thank You

- Benoit Averty @BenoitAvertyWhoz
- BenoitAvertyWhoz @BenoitAvertyWhoz

## 0.173.3 (2026-06-04)

### 🩹 Fixes

- remove hardcoded integration types ([#964](https://github.com/whoz-oss/coday/pull/964))
- **ci:** use assemble instead of build for JVM publish targets to skip flaky tests ([0828d491](https://github.com/whoz-oss/coday/commit/0828d491))
- **ci:** use assemble instead of build for JVM publish targets to skip flaky tests ([#971](https://github.com/whoz-oss/coday/pull/971), [#969](https://github.com/whoz-oss/coday/issues/969))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey
- vincent-audibert-whoz

## 0.173.2 (2026-06-04)

### 🩹 Fixes

- search files with fileContent + fileTypes now correctly filters by extension ([#970](https://github.com/whoz-oss/coday/pull/970))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.173.1 (2026-06-04)

### 🩹 Fixes

- flaky test tentative fix for CI ([#968](https://github.com/whoz-oss/coday/pull/968))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.173.0 (2026-06-04)

### 🚀 Features

- add case plugin with ReadCaseTool ([#966](https://github.com/whoz-oss/coday/pull/966))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.172.6 (2026-06-04)

### 🩹 Fixes

- wz-32399: add logs to debug tool execution errors ([#965](https://github.com/whoz-oss/coday/pull/965))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.172.5 (2026-06-03)

### 🩹 Fixes

- update api-client ([#962](https://github.com/whoz-oss/coday/pull/962))
- move tool description into expandable body in agent-config-inspect ([#957](https://github.com/whoz-oss/coday/pull/957))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.172.4 (2026-06-03)

### 🚀 Features

- **entity:** expose withRemoved on POST /by-ids and removed field on CaseResource ([#960](https://github.com/whoz-oss/coday/pull/960), [#959](https://github.com/whoz-oss/coday/issues/959))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey

## 0.172.3 (2026-06-03)

### 🩹 Fixes

- tentative fix for CI release workflow exit code 130 ([#961](https://github.com/whoz-oss/coday/pull/961))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.172.2 (2026-06-03)

### 🚀 Features

- **wz-32291:** improve answer prompt to respond to correct user, not discriminate and not use id ([0cb9debb](https://github.com/whoz-oss/coday/commit/0cb9debb))
- **wz-32291:** improve answer prompt to respond to correct user, not… ([#958](https://github.com/whoz-oss/coday/pull/958))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 0.172.1 (2026-06-03)

### 🩹 Fixes

- #wz-32400 tool parameter generation output in XML ([#956](https://github.com/whoz-oss/coday/pull/956))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.172.0 (2026-06-03)

### 🚀 Features

- #930 add home scheduler dialogs and support agent instruction execution ([#930](https://github.com/whoz-oss/coday/issues/930))
- #930 refactor background thread execution and add scheduler fallback logging ([#930](https://github.com/whoz-oss/coday/issues/930))
- #930 centralize oneshot prompt execution in thread manager ([#930](https://github.com/whoz-oss/coday/issues/930))
- #930 add home scheduler dialogs and support agent instruction e… ([#931](https://github.com/whoz-oss/coday/pull/931), [#930](https://github.com/whoz-oss/coday/issues/930))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.171.2 (2026-06-02)

### 🩹 Fixes

- attempt to avoid flaky tests in publish ([#955](https://github.com/whoz-oss/coday/pull/955))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.171.1 (2026-06-02)

### 🩹 Fixes

- **agentos-service:** fix MockK ClassCastException by passing withRemoved=false in findById stubs ([b3d10903](https://github.com/whoz-oss/coday/commit/b3d10903))
- **agentos-service:** fix MockK ClassCastException by passing withRemoved=false in findById stubs ([f6bfa3f3](https://github.com/whoz-oss/coday/commit/f6bfa3f3))
- **agentos-service:** fix MockK ClassCastException by passing withRemoved=false in findById stubs ([b6ec9167](https://github.com/whoz-oss/coday/commit/b6ec9167))
- **agentos-service:** fix MockK ClassCastException by passing withRemoved=false in findById stubs ([#954](https://github.com/whoz-oss/coday/pull/954))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.171.0 (2026-06-02)

### 🚀 Features

- lower the neo4j log level to stop being flooded ([#953](https://github.com/whoz-oss/coday/pull/953))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.170.0 (2026-06-02)

### 🚀 Features

- add userId to AgentConfigSearchRequest.kt ([#952](https://github.com/whoz-oss/coday/pull/952))

### 🩹 Fixes

- remove some outdated docs and trigger the release after a fix ([#951](https://github.com/whoz-oss/coday/pull/951))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.168.3 (2026-06-02)

### 🩹 Fixes

- wz-32164: introduce withRemoved ([2db3cadd](https://github.com/whoz-oss/coday/commit/2db3cadd))
- wz-32164: open api ([6cb3077e](https://github.com/whoz-oss/coday/commit/6cb3077e))
- wz-32164: open api ([2ad23229](https://github.com/whoz-oss/coday/commit/2ad23229))
- wz-32164: introduce withRemoved ([#940](https://github.com/whoz-oss/coday/pull/940))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- thomas.martin @thomasmartin-whoz

## 0.168.2 (2026-06-02)

### 🚀 Features

- **wz-32319:** put namespace description into systemprompt in advanced mode ([3ed44622](https://github.com/whoz-oss/coday/commit/3ed44622))
- **wz-32319:** merge user messages and improve intention prompt ([8e9960bc](https://github.com/whoz-oss/coday/commit/8e9960bc))
- **wz-32319:** fix tests ([dfbe15b1](https://github.com/whoz-oss/coday/commit/dfbe15b1))
- **wz-32319:** use retryWithFallback ([bcb8d595](https://github.com/whoz-oss/coday/commit/bcb8d595))
- **wz-32319:** put namespace description into systemprompt in advanc… ([#944](https://github.com/whoz-oss/coday/pull/944))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 0.168.1 (2026-06-02)

### 🩹 Fixes

- #WZ-32242 inject language hint in final response prompt ([#941](https://github.com/whoz-oss/coday/pull/941))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.168.0 (2026-06-02)

### 🚀 Features

- bump gemini and gpt models ([#938](https://github.com/whoz-oss/coday/pull/938))

### ❤️ Thank You

- David Palita

## 0.167.3 (2026-06-02)

### 🚀 Features

- **wz-32328:** realign intention prompt ([49bbd187](https://github.com/whoz-oss/coday/commit/49bbd187))
- **wz-32328:** add execution state ([df238df6](https://github.com/whoz-oss/coday/commit/df238df6))
- **wz-32328:** realign intention prompt ([#935](https://github.com/whoz-oss/coday/pull/935))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 0.167.2 (2026-06-01)

### 🩹 Fixes

- remove duplicated agent running event ([#936](https://github.com/whoz-oss/coday/pull/936))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.167.1 (2026-06-01)

### 🚀 Features

- **agentos:** implement multi-phase parameter enrichment for tools ([#31964](https://github.com/whoz-oss/coday/pull/31964), [#934](https://github.com/whoz-oss/coday/pull/934))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.167.0 (2026-06-01)

### 🚀 Features

- agent-config-inspect component with definition view and cross-links ([#933](https://github.com/whoz-oss/coday/pull/933))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.166.9 (2026-06-01)

### 🩹 Fixes

- #WZ-32275 Retry if the LLM produces invalid JSON ([6eccc3e6](https://github.com/whoz-oss/coday/commit/6eccc3e6))
- #WZ-32275 Retry if the LLM produces invalid JSON ([#927](https://github.com/whoz-oss/coday/pull/927))

### ❤️ Thank You

- Benoit Averty @BenoitAvertyWhoz
- BenoitAvertyWhoz @BenoitAvertyWhoz

## 0.166.8 (2026-06-01)

### 🩹 Fixes

- #WZ-32274 stop agent loop on 4xx LLM provider error ([#928](https://github.com/whoz-oss/coday/pull/928))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.166.7 (2026-06-01)

### 🩹 Fixes

- align agent resolution and find mechanism ([#929](https://github.com/whoz-oss/coday/pull/929))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.166.6 (2026-05-29)

### 🩹 Fixes

- #32262 tool repetition detection now compares args alongside tool name ([#926](https://github.com/whoz-oss/coday/pull/926), [#32262](https://github.com/whoz-oss/coday/issues/32262))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.166.5 (2026-05-29)

### 🩹 Fixes

- #WZ-32275 Improve the success rate of parameter generation to json ([e88d326d](https://github.com/whoz-oss/coday/commit/e88d326d))
- #WZ-32275 Improve the success rate of parameter generation to json ([#925](https://github.com/whoz-oss/coday/pull/925))

### ❤️ Thank You

- Benoit Averty @BenoitAvertyWhoz
- BenoitAvertyWhoz @BenoitAvertyWhoz

## 0.166.4 (2026-05-29)

### 🩹 Fixes

- wz-31596: add logs and streamline confirm mechanism ([#924](https://github.com/whoz-oss/coday/pull/924))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.166.3 (2026-05-29)

### 🩹 Fixes

- #WZ-32233 Use spring cloud eureka client implementation instead … ([#923](https://github.com/whoz-oss/coday/pull/923))

### ❤️ Thank You

- adrien-ogor-whoz

## 0.166.2 (2026-05-29)

### 🚀 Features

- **cases:** add namespace-scoped endpoint for listing cases by user ([#919](https://github.com/whoz-oss/coday/pull/919))

### 🩹 Fixes

- **cases:** add namespace-scoped endpoint for listing cases by user ([5ee68b28](https://github.com/whoz-oss/coday/commit/5ee68b28))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.166.1 (2026-05-29)

### 🩹 Fixes

- remove complex masking logic causing partial updates ([#922](https://github.com/whoz-oss/coday/pull/922))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.166.0 (2026-05-28)

### 🚀 Features

- #WZ-32223 leaner user context — omit UUID from prompt, skip block when no readable data ([#921](https://github.com/whoz-oss/coday/pull/921))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.165.4 (2026-05-28)

### 🚀 Features

- **agentos:** port IN-CHANNEL confirmation flow to AgentAdvanced (WZ-31596) ([#885](https://github.com/whoz-oss/coday/pull/885), [#862](https://github.com/whoz-oss/coday/issues/862), [#865](https://github.com/whoz-oss/coday/issues/865))

### ❤️ Thank You

- mathieu_dearmey @mathieu-dearmey
- selim-bensenouci-ep-whoz
- thomas.martin @thomasmartin-whoz
- vincent.couturier @vincent-couturier-whoz

## 0.165.3 (2026-05-28)

### 🩹 Fixes

- #WZ-31424 Remove wrong constraint on user group creation ([3dc63e30](https://github.com/whoz-oss/coday/commit/3dc63e30))
- #WZ-31424 Regenerate open api documentation ([86beaa80](https://github.com/whoz-oss/coday/commit/86beaa80))
- #WZ-31424 Remove wrong constraint on user group creation ([#918](https://github.com/whoz-oss/coday/pull/918))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.165.2 (2026-05-28)

### 🩹 Fixes

- #WZ-31424 Change permission for group ids per users ([fd3e645e](https://github.com/whoz-oss/coday/commit/fd3e645e))
- #WZ-31424 Code review ([f66e4b4a](https://github.com/whoz-oss/coday/commit/f66e4b4a))
- #WZ-31424 Change permission for group ids per users ([#916](https://github.com/whoz-oss/coday/pull/916))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.165.1 (2026-05-27)

### 🩹 Fixes

- wz-32167: endpoint to get cases concerning a user by external id ([#915](https://github.com/whoz-oss/coday/pull/915))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.165.0 (2026-05-27)

### 🚀 Features

- #32144 add sessionContext to MessageEvent for application context injection ([#913](https://github.com/whoz-oss/coday/pull/913), [#32144](https://github.com/whoz-oss/coday/issues/32144))

### ❤️ Thank You

- thomas.martin @thomasmartin-whoz
- vincent-audibert-whoz

## 0.164.1 (2026-05-27)

### 🩹 Fixes

- #WZ-31424 Add user group to permission transitive dependency check ([6aa61452](https://github.com/whoz-oss/coday/commit/6aa61452))
- #WZ-31424 Add user group to namespace child entity ([#914](https://github.com/whoz-oss/coday/pull/914))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.164.0 (2026-05-27)

### 🚀 Features

- WZ-32157 context improvements ([#912](https://github.com/whoz-oss/coday/pull/912))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.163.0 (2026-05-26)

### 🚀 Features

- #WZ-31597 ToolExecutionResult with metadata propagated to ToolResponseEvent ([#910](https://github.com/whoz-oss/coday/pull/910))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.162.2 (2026-05-25)

### 🩹 Fixes

- **agentos:** fix redirect tools in advanced mode (WZ-32112) ([#908](https://github.com/whoz-oss/coday/pull/908))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.162.1 (2026-05-22)

### 🩹 Fixes

- **agentos:** fix issue on parameters generation and tools output (WZ-31964) ([#907](https://github.com/whoz-oss/coday/pull/907))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.162.0 (2026-05-22)

### 🚀 Features

- #WZ-31982: enforce agent availability at runtime ([#893](https://github.com/whoz-oss/coday/pull/893))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.161.0 (2026-05-22)

### 🚀 Features

- #WZ-31894 return human-readable error instead of throwing on unknown agent ([#903](https://github.com/whoz-oss/coday/pull/903))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.160.3 (2026-05-22)

### 🩹 Fixes

- use npm trusted publishing ([f50403a4](https://github.com/whoz-oss/coday/commit/f50403a4))
- use npm trusted publishing ([#906](https://github.com/whoz-oss/coday/pull/906))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.160.2 (2026-05-22)

### 🩹 Fixes

- wz-31608: avoid error on role provisioning on unknown namespaces ([#897](https://github.com/whoz-oss/coday/pull/897))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.160.1 (2026-05-22)

### 🚀 Features

- **agentos:** add okhttp logging interceptor to enhance copilot plugin logs (WZ-31607) ([#905](https://github.com/whoz-oss/coday/pull/905))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.160.0 (2026-05-21)

### 🚀 Features

- #wz-32045 add headers editing to ai-provider form ([#895](https://github.com/whoz-oss/coday/pull/895))
- markdown rendering and technical events toggle in case-chat ([#902](https://github.com/whoz-oss/coday/pull/902))

### ❤️ Thank You

- cetautomatix-coday
- vincent-audibert-whoz
- vincent.audibert

## 0.159.8 (2026-05-21)

### 🩹 Fixes

- install latest npm for trusted publishing ([c53680cd](https://github.com/whoz-oss/coday/commit/c53680cd))
- bump node 24 everywhere ([0cf89ef0](https://github.com/whoz-oss/coday/commit/0cf89ef0))
- bump node 24 everywhere ([1a8e3c44](https://github.com/whoz-oss/coday/commit/1a8e3c44))
- install latest npm for trusted publishing ([#901](https://github.com/whoz-oss/coday/pull/901))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.159.7 (2026-05-21)

### 🩹 Fixes

- add NPM_TOKEN to release.yml (Run nx release) ([be4c0f59](https://github.com/whoz-oss/coday/commit/be4c0f59))
- add NPM_TOKEN to release.yml (Run nx release) ([#900](https://github.com/whoz-oss/coday/pull/900))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.159.6 (2026-05-21)

### 🩹 Fixes

- restore registry url in release.yml and add public access arg to releasePublish ([bbe935dc](https://github.com/whoz-oss/coday/commit/bbe935dc))
- restore registry url in release.yml and add public access arg to releasePublish ([#899](https://github.com/whoz-oss/coday/pull/899))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.159.5 (2026-05-21)

### 🩹 Fixes

- remove registry-url from release.yml ([c8889f27](https://github.com/whoz-oss/coday/commit/c8889f27))
- remove registry-url from release.yml ([#898](https://github.com/whoz-oss/coday/pull/898))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.159.4 (2026-05-21)

### 🚀 Features

- **agentos:** extract AgentIntentionGenerator.kt from AgentAdvanced (WZ-31597) ([#862](https://github.com/whoz-oss/coday/pull/862))

### 🩹 Fixes

- remove NPM_CONFIG_PROVENANCE ([b5c4503a](https://github.com/whoz-oss/coday/commit/b5c4503a))
- remove NPM_CONFIG_PROVENANCE ([#896](https://github.com/whoz-oss/coday/pull/896))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey
- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.159.3 (2026-05-21)

### 🩹 Fixes

- #WZ-32044 pass ToolContext with namespaceId to provideTools in ToolResolverService ([#894](https://github.com/whoz-oss/coday/pull/894))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.159.2 (2026-05-21)

### 🩹 Fixes

- wz-32042: fix mapping of defaultAgent in namespace resource to d… ([#892](https://github.com/whoz-oss/coday/pull/892))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.159.1 (2026-05-21)

### 🩹 Fixes

- #WZ-31424 Register UserGroup in permissions ([2573acf2](https://github.com/whoz-oss/coday/commit/2573acf2))
- #WZ-31424 Register UserGroup in permissions ([#891](https://github.com/whoz-oss/coday/pull/891))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.159.0 (2026-05-21)

### 🚀 Features

- wz-31608: add endpoints for role provisioning ([#890](https://github.com/whoz-oss/coday/pull/890))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.158.0 (2026-05-21)

### 🚀 Features

- #31898 tag agent and user messages with XML in LLM context ([#883](https://github.com/whoz-oss/coday/pull/883), [#31898](https://github.com/whoz-oss/coday/issues/31898))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.157.0 (2026-05-21)

### 🚀 Features

- #31607 make StandardTool.execute and executeWithJson suspend ([#882](https://github.com/whoz-oss/coday/pull/882), [#31607](https://github.com/whoz-oss/coday/issues/31607))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.156.0 (2026-05-21)

### 🚀 Features

- #31893 environment-level default agent fallback ([#874](https://github.com/whoz-oss/coday/pull/874), [#31893](https://github.com/whoz-oss/coday/issues/31893))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.155.1 (2026-05-20)

### 🩹 Fixes

- #WZ-31424 Fix user group unique indices creation ([1356dc40](https://github.com/whoz-oss/coday/commit/1356dc40))
- #WZ-31424 Fix user group unique indices creation ([#888](https://github.com/whoz-oss/coday/pull/888))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.155.0 (2026-05-20)

### 🚀 Features

- #wz-31644 implement permission in user group apis ([17e9d14c](https://github.com/whoz-oss/coday/commit/17e9d14c))
- #wz-31644 implement permission in user group apis ([#884](https://github.com/whoz-oss/coday/pull/884))

### ❤️ Thank You

- AlanMenantWhoz @AlanMenantWhoz
- mbarroux @mickael-barroux-whoz

## 0.154.0 (2026-05-20)

### 🚀 Features

- wz-31610: change param name of live ([#886](https://github.com/whoz-oss/coday/pull/886))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.153.1 (2026-05-20)

### 🚀 Features

- **agentos:** enhance security filter (WZ-31881) ([#881](https://github.com/whoz-oss/coday/pull/881))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.153.0 (2026-05-19)

### 🚀 Features

- user-level overlays for Tools + LLM (#wz-31189) ([#837](https://github.com/whoz-oss/coday/pull/837), [#811](https://github.com/whoz-oss/coday/issues/811))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 0.152.0 (2026-05-19)

### 🚀 Features

- #WZ-31611 add agent config external metadata ([17274bab](https://github.com/whoz-oss/coday/commit/17274bab))
- #WZ-31611 add externalMetadataJson to AgentConfigNode ([cb67abb6](https://github.com/whoz-oss/coday/commit/cb67abb6))
- #WZ-31611 update openapi to add externalMetadata to AgentConfig ([0d5de149](https://github.com/whoz-oss/coday/commit/0d5de149))
- #WZ-31611 add agent config external metadata ([#879](https://github.com/whoz-oss/coday/pull/879))

### ❤️ Thank You

- Frédéric Delsert @fdelsert-whoz

## 0.151.0 (2026-05-19)

### 🚀 Features

- #WZ-31607 smarter cleanup of deployed plugins ([#873](https://github.com/whoz-oss/coday/pull/873))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.150.0 (2026-05-19)

### 🚀 Features

- #wz-31876 list available agents for user external id ([8b5bd437](https://github.com/whoz-oss/coday/commit/8b5bd437))
- #wz-31876 list available agents for user external id ([ce0d1084](https://github.com/whoz-oss/coday/commit/ce0d1084))
- #wz-31876 update openapi spec ([1c536505](https://github.com/whoz-oss/coday/commit/1c536505))

### ❤️ Thank You

- mbarroux @mickael-barroux-whoz

## 0.149.0 (2026-05-19)

### 🚀 Features

- #wz-31875 endpoints to deploy and undeploy agents ([4a3d323d](https://github.com/whoz-oss/coday/commit/4a3d323d))
- #31875 Add tests ([#31875](https://github.com/whoz-oss/coday/issues/31875))
- #WZ-31424 Update openapi ([f5c4bb39](https://github.com/whoz-oss/coday/commit/f5c4bb39))
- #WZ-31875 Code review ([9859547d](https://github.com/whoz-oss/coday/commit/9859547d))
- #WZ-31875 remove unused import ([9d2bf0b2](https://github.com/whoz-oss/coday/commit/9d2bf0b2))
- #WZ-31875: Deploy agent into namespace ([#878](https://github.com/whoz-oss/coday/pull/878))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz
- mbarroux @mickael-barroux-whoz

## 0.148.0 (2026-05-18)

### 🚀 Features

- #WZ-31424 Rename user group API fields ([1895af0b](https://github.com/whoz-oss/coday/commit/1895af0b))
- #WZ-31424 Fix http file ([6477704c](https://github.com/whoz-oss/coday/commit/6477704c))
- #WZ-31424 Rename user group API fields ([#877](https://github.com/whoz-oss/coday/pull/877))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.147.0 (2026-05-18)

### 🚀 Features

- wz-31609 add support of vllm with headers ([2bcd23fb](https://github.com/whoz-oss/coday/commit/2bcd23fb))
- npx ops ([25c23bde](https://github.com/whoz-oss/coday/commit/25c23bde))
- wz-31609 add support of vllm with headers ([#876](https://github.com/whoz-oss/coday/pull/876))

### ❤️ Thank You

- Yannick Bridé @yannick-bride-whoz
- yannick.bride

## 0.146.0 (2026-05-18)

### 🚀 Features

- wz-31610: namespace id to federation id bridge ([#870](https://github.com/whoz-oss/coday/pull/870))

### ❤️ Thank You

- mathieu_dearmey @mathieu-dearmey
- Thomas MARTIN @thomasmartin-whoz

## 0.145.1 (2026-05-15)

### 🚀 Features

- **agentos:** enhance spring cloud config and ensure correct log format (WZ-31881) ([#872](https://github.com/whoz-oss/coday/pull/872))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.145.0 (2026-05-13)

### 🚀 Features

- add PWA support for mobile installation ([0ca77e34](https://github.com/whoz-oss/coday/commit/0ca77e34))
- return pr ([08e2578a](https://github.com/whoz-oss/coday/commit/08e2578a))
- update pnpm-lock ([0651bd35](https://github.com/whoz-oss/coday/commit/0651bd35))

### 🩹 Fixes

- #603 make mission and task controls mobile-friendly ([#603](https://github.com/whoz-oss/coday/issues/603))
- #603 make mission and task controls mobile-friendly ([#603](https://github.com/whoz-oss/coday/issues/603))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz

## 0.144.2 (2026-05-13)

### 🩹 Fixes

- #31424 Fix autocomplete query ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31424 Fix autocomplete query ([#871](https://github.com/whoz-oss/coday/pull/871), [#31424](https://github.com/whoz-oss/coday/issues/31424))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.144.1 (2026-05-13)

### 🚀 Features

- **agentos:** add repetition detection mechanism on AgentAdvanced (WZ-31597) ([#861](https://github.com/whoz-oss/coday/pull/861))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.144.0 (2026-05-12)

### 🚀 Features

- #31783 call default agent - namespace defaultAgentName + routing fallback ([#854](https://github.com/whoz-oss/coday/pull/854), [#31783](https://github.com/whoz-oss/coday/issues/31783))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.143.0 (2026-05-12)

### 🚀 Features

- #31424 Rename user groups relations ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31424 Rename user groups relations ([#864](https://github.com/whoz-oss/coday/pull/864), [#31424](https://github.com/whoz-oss/coday/issues/31424))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.142.0 (2026-05-12)

### 🚀 Features

- #31424 Implement search users with user groups by external id ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31424 Code review ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31424 Implement search users with user groups by external id ([#863](https://github.com/whoz-oss/coday/pull/863), [#31424](https://github.com/whoz-oss/coday/issues/31424))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.141.0 (2026-05-12)

### 🚀 Features

- #31681 REDIRECT internal integration tool ([#852](https://github.com/whoz-oss/coday/pull/852), [#31681](https://github.com/whoz-oss/coday/issues/31681))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.140.1 (2026-05-11)

### 🚀 Features

- **agentos:** add retry mechanism on resolveIntentionAndTool (WZ-31597) ([4708dfc2](https://github.com/whoz-oss/coday/commit/4708dfc2))

### ❤️ Thank You

- vincent.couturier @vincent-couturier-whoz

## 0.140.0 (2026-05-11)

### 🚀 Features

- #31644 Implement DELETE user group endpoint ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Fix unique indices in case of soft deletion ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Add missing transactions ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Fix after coday review ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Implement DELETE user group endpoint ([#851](https://github.com/whoz-oss/coday/pull/851), [#31644](https://github.com/whoz-oss/coday/issues/31644))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.139.0 (2026-05-11)

### 🚀 Features

- #858 Add button "open in full view" on the card ([#858](https://github.com/whoz-oss/coday/issues/858))
- #858 Add button "open in full view" on the card ([#859](https://github.com/whoz-oss/coday/pull/859), [#858](https://github.com/whoz-oss/coday/issues/858))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.138.0 (2026-05-11)

### 🚀 Features

- #855 Add a drawer to quickly display and answer threads in the global task control ([#855](https://github.com/whoz-oss/coday/issues/855))
- #855 Merge master ([#855](https://github.com/whoz-oss/coday/issues/855))
- #855 Add a drawer to quickly display and answer threads in the … ([#856](https://github.com/whoz-oss/coday/pull/856), [#855](https://github.com/whoz-oss/coday/issues/855))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.137.5 (2026-05-11)

### 🩹 Fixes

- **agentos-api-client:** fix missed user group generated client files (WZ-31597) ([#857](https://github.com/whoz-oss/coday/pull/857))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.137.4 (2026-05-10)

### 🩹 Fixes

- allow voice in desktop apps + temporary fix user-group-controller build ([c670cf36](https://github.com/whoz-oss/coday/commit/c670cf36))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.137.3 (2026-05-07)

### 🚀 Features

- wz-31595: add run configuration for whoz registered agentos ([#849](https://github.com/whoz-oss/coday/pull/849))
- **agentos:** agent advanced execution mode part 1  (WZ-31597) ([#846](https://github.com/whoz-oss/coday/pull/846))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz
- Vincent Couturier - Whoz @vincent-couturier-whoz

## 0.137.2 (2026-05-07)

### 🩹 Fixes

- **agentos-service:** explicitly publish bootJar artifact to maven repository ([28e60d4d](https://github.com/whoz-oss/coday/commit/28e60d4d))
- **agentos-service:** explicitly publish bootJar artifact to maven repository ([#850](https://github.com/whoz-oss/coday/pull/850))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.137.1 (2026-05-07)

### 🩹 Fixes

- **agentos-service:** publish bootJar instead of plain jar for docker and maven ([466c8762](https://github.com/whoz-oss/coday/commit/466c8762))
- **agentos-service:** publish bootJar instead of plain jar for docker and maven ([#848](https://github.com/whoz-oss/coday/pull/848))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.137.0 (2026-05-07)

### 🚀 Features

- #31644 Create user if not existing when creating a user group ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Implement user group edit ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 address review - POST instead of PUT, intersection validation, blank check, verifyOrder ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Code review ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 add schema ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Code review ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Code review ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Update openapi ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Implement user group edit ([#845](https://github.com/whoz-oss/coday/pull/845), [#31644](https://github.com/whoz-oss/coday/issues/31644))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.136.0 (2026-05-07)

### 🚀 Features

- #WZ-31607 add ToolContext to StandardTool.execute signature ([#823](https://github.com/whoz-oss/coday/pull/823))

### ❤️ Thank You

- m1
- vincent-audibert-whoz

## 0.135.0 (2026-05-07)

### 🚀 Features

- add possibility to provide agentos hostname ([#847](https://github.com/whoz-oss/coday/pull/847))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.134.0 (2026-05-06)

### 🚀 Features

- #31644 Save users to user group ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Fix style ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Remove unused code ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Update openapi doc ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Implement get user group ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Save users to user group ([#844](https://github.com/whoz-oss/coday/pull/844), [#31644](https://github.com/whoz-oss/coday/issues/31644))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.133.0 (2026-05-06)

### 🚀 Features

- #31644 Save agents to user groups ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Fix rebase ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Update openapi spec ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Clean code ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Clean code ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Code review ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Code review ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Update openapi ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Add constraint ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Save agents to user groups ([#835](https://github.com/whoz-oss/coday/pull/835), [#31644](https://github.com/whoz-oss/coday/issues/31644))
- **ci:** split validate workflow into parallel ts/jvm jobs with merge gate ([#842](https://github.com/whoz-oss/coday/pull/842), [#841](https://github.com/whoz-oss/coday/issues/841))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz
- Mathieu De Armey @mathieu-dearmey

## 0.132.2 (2026-05-06)

### 🚀 Features

- set up nx workspace ([#839](https://github.com/whoz-oss/coday/pull/839))
- **nx-cloud:** setup nx cloud workspace ([28ea00b9](https://github.com/whoz-oss/coday/commit/28ea00b9))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey

## 0.132.1 (2026-05-05)

### 🩹 Fixes

- #826 replace Thread.sleep polling with coroutine flow-based waiting in tests ([#831](https://github.com/whoz-oss/coday/pull/831), [#826](https://github.com/whoz-oss/coday/issues/826))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.132.0 (2026-05-05)

### 🚀 Features

- #31424 Add UserGroup model ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31424 Add externalId to Namespace ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31424 Implement GET user-groups endpoint ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31424 Implement POST user-groups endpoint ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31424 Add integrity constraints ([#31424](https://github.com/whoz-oss/coday/issues/31424))
- #31644 Fix after code review ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Generate open api documentation ([#31644](https://github.com/whoz-oss/coday/issues/31644))
- #31644 Implement get and create user group ([#821](https://github.com/whoz-oss/coday/pull/821), [#31644](https://github.com/whoz-oss/coday/issues/31644))

### ❤️ Thank You

- alan @AlanMenantWhoz
- AlanMenantWhoz @AlanMenantWhoz

## 0.131.2 (2026-05-05)

### 🩹 Fixes

- PR #832 review follow-ups (audit log, UX fallback, test pin, rename) ([#834](https://github.com/whoz-oss/coday/pull/834), [#832](https://github.com/whoz-oss/coday/issues/832))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 0.131.1 (2026-05-05)

### 🩹 Fixes

- relax super-admin creation/update via API with self-rule ([#832](https://github.com/whoz-oss/coday/pull/832), [#811](https://github.com/whoz-oss/coday/issues/811))

### ❤️ Thank You

- selim-bensenouci-ep-whoz

## 0.131.0 (2026-05-05)

### 🚀 Features

- wz-31595: register agentos on eureka ([#822](https://github.com/whoz-oss/coday/pull/822))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.130.0 (2026-05-05)

### 🚀 Features

- tag-based project selection for release pipeline ([#829](https://github.com/whoz-oss/coday/pull/829))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey

## 0.129.0 (2026-05-05)

### 🚀 Features

- #WZ-31326 use AgentConfig entities in AgentService resolution ([#770](https://github.com/whoz-oss/coday/pull/770))

### 🩹 Fixes

- deployPlugins cleans stale plugin JARs before rebuilding ([#820](https://github.com/whoz-oss/coday/pull/820))

### ❤️ Thank You

- cetautomatix-coday
- m1
- vincent-audibert-whoz
- vincent.audibert

## 0.128.0 (2026-04-30)

### 🚀 Features

- #817 add filter by star and add star on card ([#817](https://github.com/whoz-oss/coday/issues/817))
- #817 add Control Center menu and toggle thread done state ([#817](https://github.com/whoz-oss/coday/issues/817))
- #817 update ui disabled on task create modal ([#817](https://github.com/whoz-oss/coday/issues/817))
- #817 add possibility to navigate to project ([#817](https://github.com/whoz-oss/coday/issues/817))

### 🩹 Fixes

- #603 make mission and task controls mobile-friendly ([#603](https://github.com/whoz-oss/coday/issues/603))
- #817 return pr ([#817](https://github.com/whoz-oss/coday/issues/817))
- #817 return on global mission control ([#818](https://github.com/whoz-oss/coday/pull/818), [#817](https://github.com/whoz-oss/coday/issues/817))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.127.0 (2026-04-28)

### 🚀 Features

- publish agentos-service and plugins to GitHub Packages ([#814](https://github.com/whoz-oss/coday/pull/814))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey

## 0.126.0 (2026-04-27)

### 🚀 Features

- #799 add Whisper audio transcription as alternative voice input ([#800](https://github.com/whoz-oss/coday/pull/800), [#799](https://github.com/whoz-oss/coday/issues/799))

### 🩹 Fixes

- #WZ-31209 maxTokens for OpenAI/Gemini and relax AiModel uniqueness to alias-only ([#797](https://github.com/whoz-oss/coday/pull/797))
- skip publish jobs when no version bump was produced and include jvm projects in release ([2335dbd9](https://github.com/whoz-oss/coday/commit/2335dbd9))
- skip publish jobs when no version bump was produced and include agentos projects in release ([#804](https://github.com/whoz-oss/coday/pull/804))
- derive new version from projectsVersionData when using multiple release groups ([e3efe310](https://github.com/whoz-oss/coday/commit/e3efe310))
- #801 replay ChoiceEvent on thread reconnection ([#802](https://github.com/whoz-oss/coday/pull/802), [#801](https://github.com/whoz-oss/coday/issues/801))
- derive new version from projectsVersionData when using multiple release groups ([#808](https://github.com/whoz-oss/coday/pull/808))
- restore lockstep versioning and fix releasePublish for JVM projects ([c78c9c01](https://github.com/whoz-oss/coday/commit/c78c9c01))
- restore lockstep versioning and fix releasePublish for JVM projects ([#813](https://github.com/whoz-oss/coday/pull/813))

### ❤️ Thank You

- cetautomatix-coday
- m1
- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey
- vincent-audibert-whoz

## 0.125.4 (2026-04-23)

### 🚀 Features

- #31170 bash plugin - exposes configured bash commands as tools ([#786](https://github.com/whoz-oss/coday/pull/786), [#31170](https://github.com/whoz-oss/coday/issues/31170))
- #WZ-31170 port tmux tools as agentos-tmux-plugin ([#785](https://github.com/whoz-oss/coday/pull/785))
- unified npm & JAR release pipeline via Nx ([#796](https://github.com/whoz-oss/coday/pull/796))

### 🩹 Fixes

- move release git config to version and changelog subcommands ([3df26ec4](https://github.com/whoz-oss/coday/commit/3df26ec4))
- move release git config to version and changelog subcommands ([#798](https://github.com/whoz-oss/coday/pull/798))

### ❤️ Thank You

- cetautomatix-coday
- m1
- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey
- Vincent Palita @vincent-palita-whoz
- vincent.audibert

## 0.125.3 (2026-04-22)

### 🩹 Fixes

- #794 allow home navigation and hide worktree for forced projects ([#794](https://github.com/whoz-oss/coday/issues/794))
- #794 allow home navigation and hide worktree for forced projects ([#795](https://github.com/whoz-oss/coday/pull/795), [#794](https://github.com/whoz-oss/coday/issues/794))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.125.2 (2026-04-22)

### 🩹 Fixes

- #0789 replace GqlParams.StringParam.alias with plain $alias in Cypher query ([#790](https://github.com/whoz-oss/coday/pull/790), [#0789](https://github.com/whoz-oss/coday/issues/0789))
- #792 case list does not scroll in its drawer ([#793](https://github.com/whoz-oss/coday/pull/793), [#792](https://github.com/whoz-oss/coday/issues/792))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.125.1 (2026-04-22)

### 🩹 Fixes

- #788 case-chat vertical scroll with magnetic auto-scroll and floating button ([#791](https://github.com/whoz-oss/coday/pull/791), [#788](https://github.com/whoz-oss/coday/issues/788))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.125.0 (2026-04-21)

### 🚀 Features

- #781 OAuth discovery support for HTTP integrations (RFC 8414 / OIDC) ([#783](https://github.com/whoz-oss/coday/pull/783), [#781](https://github.com/whoz-oss/coday/issues/781))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.124.2 (2026-04-21)

### 🩹 Fixes

- extend thread retention to 30d/90d and fix cleanup bugs ([#784](https://github.com/whoz-oss/coday/pull/784))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.124.1 (2026-04-21)

### 🩹 Fixes

- remove duplicate addAnswerEvent calls — persistence handled by agent.run() ([#780](https://github.com/whoz-oss/coday/pull/780))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.124.0 (2026-04-20)

### 🚀 Features

- add mission control dashboards and worktree mission flow ([335ad02d](https://github.com/whoz-oss/coday/commit/335ad02d))
- use backend pendingInvite for mission statuses ([475a9fc5](https://github.com/whoz-oss/coday/commit/475a9fc5))
- fix confirm dialog template and close payload ([30bc9385](https://github.com/whoz-oss/coday/commit/30bc9385))
- add FormsModule to confirm dialog imports ([7191703c](https://github.com/whoz-oss/coday/commit/7191703c))
- extract confirm dialog template and styles ([0026b340](https://github.com/whoz-oss/coday/commit/0026b340))
- delete associated branch when removing worktree ([1d2589f7](https://github.com/whoz-oss/coday/commit/1d2589f7))
- add global SSE stream for Mission Control ([0182bda7](https://github.com/whoz-oss/coday/commit/0182bda7))
- mission control renamed to task control, home page refactor ([cabefdb0](https://github.com/whoz-oss/coday/commit/cabefdb0))
- add task reactivation and refine global task control ([a3ca8ed5](https://github.com/whoz-oss/coday/commit/a3ca8ed5))
- issue global mission control ([#744](https://github.com/whoz-oss/coday/pull/744))

### 🩹 Fixes

- address PR review feedback on global task control ([4ead9fdf](https://github.com/whoz-oss/coday/commit/4ead9fdf))

### ❤️ Thank You

- Benjamin Valdes @benjamin-valdes-whoz
- Benjamin VALDES @benjamin-valdes-whoz

## 0.123.0 (2026-04-18)

### 🚀 Features

- #775 AgentOS case list — collapsible drawer with ds-entity-list ([#776](https://github.com/whoz-oss/coday/pull/776), [#775](https://github.com/whoz-oss/coday/issues/775))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.122.0 (2026-04-18)

### 🚀 Features

- #764 local testing team — Chromay and Playwrighty agents ([#765](https://github.com/whoz-oss/coday/pull/765), [#764](https://github.com/whoz-oss/coday/issues/764))
- #773 AgentOS admin view for user management ([#774](https://github.com/whoz-oss/coday/pull/774), [#773](https://github.com/whoz-oss/coday/issues/773))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.121.2 (2026-04-17)

### 🩹 Fixes

- remove 'push' from git danger keywords ([#772](https://github.com/whoz-oss/coday/pull/772))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.121.1 (2026-04-17)

### 🩹 Fixes

- #768 token-usage back button replaces logo with proper back navigation ([#768](https://github.com/whoz-oss/coday/issues/768))
- #768 token-usage back button replaces logo with proper back navi… ([#769](https://github.com/whoz-oss/coday/pull/769), [#768](https://github.com/whoz-oss/coday/issues/768))

### ❤️ Thank You

- Louis-Alexandre Celton @la-celton-whoz
- louis-alexandre.celton @la-celton-whoz

## 0.121.0 (2026-04-17)

### 🚀 Features

- #31326 add AgentConfig entity with CRUD, Neo4j persistence and tests ([#762](https://github.com/whoz-oss/coday/pull/762), [#31326](https://github.com/whoz-oss/coday/issues/31326))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.120.0 (2026-04-17)

### 🚀 Features

- #31209 namespace-level LLM configuration (LlmConfig + LlmModelConfig entities) ([#746](https://github.com/whoz-oss/coday/pull/746), [#31209](https://github.com/whoz-oss/coday/issues/31209))

### ❤️ Thank You

- cetautomatix-coday
- m1
- vincent.audibert

## 0.119.0 (2026-04-17)

### 🚀 Features

- wz-28819: neo4j persistence doc ([303ef985](https://github.com/whoz-oss/coday/commit/303ef985))
- wz-28819: Graph relationships added for Case, Namespace and IntegrationConfig ([8efc89a1](https://github.com/whoz-oss/coday/commit/8efc89a1))
- wz-28819: use relations for queries and remove id property ([1dc97993](https://github.com/whoz-oss/coday/commit/1dc97993))
- wz-28819: use relations for case events ([3d9e61fa](https://github.com/whoz-oss/coday/commit/3d9e61fa))
- wz-28819: remove stubbing that was destroying properties on save of linked nodes ([dbd8ab22](https://github.com/whoz-oss/coday/commit/dbd8ab22))
- #WZ-31326 add optional configPath to Namespace entity ([#757](https://github.com/whoz-oss/coday/pull/757))
- **agentos-service:** add CREATED_BY link between case and user ([f0f2131b](https://github.com/whoz-oss/coday/commit/f0f2131b))

### ❤️ Thank You

- cetautomatix-coday
- thomas.martin @thomasmartin-whoz
- vincent.audibert
- vincent.couturier @vincent-couturier-whoz

## 0.118.2 (2026-04-16)

### 🚀 Features

- **agentos:** add file access plugin — ISO Coday TypeScript V1 ([#697](https://github.com/whoz-oss/coday/pull/697))

### 🩹 Fixes

- #655 scheduler threads crash on execution - addAnswerEvent on undefined context ([#763](https://github.com/whoz-oss/coday/pull/763), [#655](https://github.com/whoz-oss/coday/issues/655))

### ❤️ Thank You

- cetautomatix-coday
- m1
- selim-bensenouci-ep-whoz
- vincent.audibert

## 0.118.1 (2026-04-16)

### 🩹 Fixes

- #760 basecamp oauth silent token refresh before full re-auth ([#761](https://github.com/whoz-oss/coday/pull/761), [#760](https://github.com/whoz-oss/coday/issues/760))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.118.0 (2026-04-16)

### 🚀 Features

- #31416 remove TextChunkEvents from saved case events ([#754](https://github.com/whoz-oss/coday/pull/754), [#31416](https://github.com/whoz-oss/coday/issues/31416))
- #562 add Zendesk tools to browse categories, sections and articles ([#759](https://github.com/whoz-oss/coday/pull/759), [#562](https://github.com/whoz-oss/coday/issues/562))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.117.2 (2026-04-15)

### 🩹 Fixes

- #752 use chooseOption for tool confirmation prompt instead of promptText ([#753](https://github.com/whoz-oss/coday/pull/753), [#752](https://github.com/whoz-oss/coday/issues/752))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.117.1 (2026-04-13)

### 🩹 Fixes

- #715 deduplicate tools by name in Toolbox to prevent AI provider… ([#731](https://github.com/whoz-oss/coday/pull/731), [#715](https://github.com/whoz-oss/coday/issues/715), [#730](https://github.com/whoz-oss/coday/issues/730))

### ❤️ Thank You

- Louis-Alexandre Celton @la-celton-whoz

## 0.117.0 (2026-04-13)

### 🚀 Features

- #31353 add description field to IntegrationConfig and inject into agent prompt ([#747](https://github.com/whoz-oss/coday/pull/747), [#31353](https://github.com/whoz-oss/coday/issues/31353))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.116.0 (2026-04-13)

### 🚀 Features

- #748 project deletion from the Projects view ([#749](https://github.com/whoz-oss/coday/pull/749), [#748](https://github.com/whoz-oss/coday/issues/748))

### ❤️ Thank You

- Louis-Alexandre Celton @la-celton-whoz

## 0.115.3 (2026-04-12)

### 🩹 Fixes

- oauthRedirectUri for MCP Oauth ([728cb64e](https://github.com/whoz-oss/coday/commit/728cb64e))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.115.2 (2026-04-11)

### 🩹 Fixes

- desktop-twin package ([735040da](https://github.com/whoz-oss/coday/commit/735040da))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.115.1 (2026-04-09)

### 🩹 Fixes

- #WZ-31310 and #WZ-31311 user fixes in logs and local mode ([#738](https://github.com/whoz-oss/coday/pull/738))

### ❤️ Thank You

- cetautomatix-coday
- m1
- vincent.audibert

## 0.115.0 (2026-04-09)

### 🚀 Features

- WZ-28819: neoj repositories ([#718](https://github.com/whoz-oss/coday/pull/718))
- wz-28819: remove file system repositories ([#739](https://github.com/whoz-oss/coday/pull/739))
- #WZ-30532 tool configuration at namespace level ([#729](https://github.com/whoz-oss/coday/pull/729))

### 🩹 Fixes

- force release ([4bda3aba](https://github.com/whoz-oss/coday/commit/4bda3aba))

### ❤️ Thank You

- cetautomatix-coday
- m1
- Thomas MARTIN @thomasmartin-whoz
- Vincent Palita @vincent-palita-whoz
- vincent.audibert

## 0.114.2 (2026-04-03)

### 🩹 Fixes

- #725 CONFLUENCE__getPage include version and properties via API v2 params ([#726](https://github.com/whoz-oss/coday/pull/726), [#725](https://github.com/whoz-oss/coday/issues/725))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.114.1 (2026-04-03)

### 🩹 Fixes

- #720 FABs use position:absolute so sidenav doesn't hide them ([#721](https://github.com/whoz-oss/coday/pull/721), [#720](https://github.com/whoz-oss/coday/issues/720))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.114.0 (2026-04-03)

### 🚀 Features

- #30778 implement core user registry in AgentOS ([#708](https://github.com/whoz-oss/coday/pull/708), [#30778](https://github.com/whoz-oss/coday/issues/30778))

### ❤️ Thank You

- cetautomatix-coday
- m1
- vincent.audibert

## 0.113.1 (2026-04-03)

### 🩹 Fixes

- desktop-twin wrong configs ([#722](https://github.com/whoz-oss/coday/pull/722))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.113.0 (2026-04-03)

### 🚀 Features

- Add Chrome mcp configuration to coday.template.yaml ([#716](https://github.com/whoz-oss/coday/pull/716))

### ❤️ Thank You

- David Palita

## 0.112.0 (2026-04-03)

### 🚀 Features

- #715 GIT_WORKTREE — postCreateScript hook on worktree creation ([#715](https://github.com/whoz-oss/coday/issues/715))
- #715 review ([#715](https://github.com/whoz-oss/coday/issues/715))
- #715 GIT_WORKTREE — postCreateScript hook on worktree creation ([#717](https://github.com/whoz-oss/coday/pull/717), [#715](https://github.com/whoz-oss/coday/issues/715))

### ❤️ Thank You

- Louis-Alexandre Celton @la-celton-whoz
- louis-alexandre.celton @la-celton-whoz

## 0.111.1 (2026-04-02)

### 🩹 Fixes

- regenerate lockfile for Angular v21 resolution ([98e3060d](https://github.com/whoz-oss/coday/commit/98e3060d))
- regenerate lockfile for Angular v21 resolution ([#709](https://github.com/whoz-oss/coday/pull/709))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.111.0 (2026-04-02)

### 🚀 Features

- multiple preview entries per project ([#699](https://github.com/whoz-oss/coday/pull/699), [#698](https://github.com/whoz-oss/coday/issues/698))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey

## 0.110.0 (2026-04-02)

### 🚀 Features

- resolve {{projectRoot}} token in MCP server config fields ([efebd432](https://github.com/whoz-oss/coday/commit/efebd432))
- resolve {{projectRoot}} token in MCP server config fields ([#706](https://github.com/whoz-oss/coday/pull/706))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.109.0 (2026-04-02)

### 🚀 Features

- force build ([11b8c6f1](https://github.com/whoz-oss/coday/commit/11b8c6f1))

### 🩹 Fixes

- add GITHUB_TOKEN for pnpm install in macos host ([#705](https://github.com/whoz-oss/coday/pull/705))
- force build ([d540142f](https://github.com/whoz-oss/coday/commit/d540142f))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.108.1 (2026-04-01)

### 🩹 Fixes

- #701 invalidate OAuth token on 401, surface 403 as permission error ([#702](https://github.com/whoz-oss/coday/pull/702), [#701](https://github.com/whoz-oss/coday/issues/701))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.108.0 (2026-04-01)

### 🚀 Features

- coday-twin enhancements ([#703](https://github.com/whoz-oss/coday/pull/703))

### 🩹 Fixes

- ensure lint staged uses project version of prettier ([c3478929](https://github.com/whoz-oss/coday/commit/c3478929))
- ensure lint staged uses project version of prettier ([#700](https://github.com/whoz-oss/coday/pull/700))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey
- Vincent Palita @vincent-palita-whoz

## 0.107.3 (2026-03-31)

### 🩹 Fixes

- #691 file exchange drawer close button goes off-screen with wide content ([#691](https://github.com/whoz-oss/coday/issues/691))
- #691 file exchange drawer close button goes off-screen with wide content ([#692](https://github.com/whoz-oss/coday/pull/692), [#691](https://github.com/whoz-oss/coday/issues/691))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.107.2 (2026-03-31)

### 🩹 Fixes

- #688 backfill username from email for existing users ([#689](https://github.com/whoz-oss/coday/pull/689), [#688](https://github.com/whoz-oss/coday/issues/688))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.107.1 (2026-03-27)

### 🩹 Fixes

- add close button to share thread panel ([#683](https://github.com/whoz-oss/coday/pull/683), [#682](https://github.com/whoz-oss/coday/issues/682))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.107.0 (2026-03-27)

### 🚀 Features

- replace dialogs with full-page list components ([#681](https://github.com/whoz-oss/coday/pull/681))

### ❤️ Thank You

- cetautomatix-coday
- vincent.audibert

## 0.106.0 (2026-03-27)

### 🚀 Features

- add generic entity-list for project and prompt list ([#614](https://github.com/whoz-oss/coday/pull/614))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.105.3 (2026-03-27)

### 🩹 Fixes

- #671 remove_worktree accepts optional projectName for legacy worktrees ([#674](https://github.com/whoz-oss/coday/pull/674), [#671](https://github.com/whoz-oss/coday/issues/671))
- #670 improve modal/background contrast with border, shadow and blurred backdrop ([#673](https://github.com/whoz-oss/coday/pull/673), [#670](https://github.com/whoz-oss/coday/issues/670), [#2](https://github.com/whoz-oss/coday/issues/2), [#1](https://github.com/whoz-oss/coday/issues/1))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.105.2 (2026-03-26)

### 🩹 Fixes

- #653 use updateThread() in thread tool to preserve starring on rename ([#664](https://github.com/whoz-oss/coday/pull/664), [#653](https://github.com/whoz-oss/coday/issues/653))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.105.1 (2026-03-26)

### 🩹 Fixes

- #651 fix node process leaks in MCP and thread lifecycle ([#651](https://github.com/whoz-oss/coday/issues/651))
- #651 fix node process leaks in MCP and thread lifecycle ([#662](https://github.com/whoz-oss/coday/pull/662), [#651](https://github.com/whoz-oss/coday/issues/651))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey

## 0.105.0 (2026-03-26)

### 🚀 Features

- wz-30856: display text chunks streams in agentos-ui ([#663](https://github.com/whoz-oss/coday/pull/663))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz

## 0.104.7 (2026-03-26)

### 🩹 Fixes

- #654 optimistic star update to prevent race condition on thread list refresh ([#665](https://github.com/whoz-oss/coday/pull/665), [#654](https://github.com/whoz-oss/coday/issues/654))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.104.6 (2026-03-26)

### 🩹 Fixes

- #652 inconsistent sub-thread content display on expand ([#652](https://github.com/whoz-oss/coday/issues/652))
- #652 inconsistent sub-thread content display on expand ([#668](https://github.com/whoz-oss/coday/pull/668), [#652](https://github.com/whoz-oss/coday/issues/652))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey

## 0.104.5 (2026-03-26)

### 🩹 Fixes

- #666 remove_worktree falls back to prune when path is missing ([#667](https://github.com/whoz-oss/coday/pull/667), [#666](https://github.com/whoz-oss/coday/issues/666))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.104.4 (2026-03-26)

### 🩹 Fixes

- #660 remove disconnect timeout to decouple agent execution from SSE lifecycle ([#661](https://github.com/whoz-oss/coday/pull/661), [#660](https://github.com/whoz-oss/coday/issues/660))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.104.3 (2026-03-26)

### 🩹 Fixes

- correct editFiles tool name ([#656](https://github.com/whoz-oss/coday/pull/656))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.104.2 (2026-03-25)

### 🩹 Fixes

- #657 UI visual regressions post PR #644 ([#657](https://github.com/whoz-oss/coday/issues/657), [#644](https://github.com/whoz-oss/coday/issues/644))
- #657 UI visual regressions post PR #644 ([#658](https://github.com/whoz-oss/coday/pull/658), [#657](https://github.com/whoz-oss/coday/issues/657), [#644](https://github.com/whoz-oss/coday/issues/644))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey

## 0.104.1 (2026-03-25)

### 🩹 Fixes

- hide share button when auth is disabled ([74f2729c](https://github.com/whoz-oss/coday/commit/74f2729c))
- hide "Share thread" button when not in auth/multi-user mode ([#642](https://github.com/whoz-oss/coday/pull/642), [#640](https://github.com/whoz-oss/coday/issues/640), [#622](https://github.com/whoz-oss/coday/issues/622), [#628](https://github.com/whoz-oss/coday/issues/628))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey

## 0.104.0 (2026-03-25)

### 🚀 Features

- #634 move manual delegation to async with result emission ([#647](https://github.com/whoz-oss/coday/pull/647), [#634](https://github.com/whoz-oss/coday/issues/634))

### 🩹 Fixes

- #643 thread list after github button, no height cap, transparent bg ([#643](https://github.com/whoz-oss/coday/issues/643))
- #643 sidenav thread list layout — collapsible settings, sticky header, proper scroll ([#643](https://github.com/whoz-oss/coday/issues/643))
- #643 move control center to sticky bottom ([#643](https://github.com/whoz-oss/coday/issues/643))
- #643 control center polish — border, hub icon, capitalisation ([#643](https://github.com/whoz-oss/coday/issues/643))
- #643 restore control center max-height, partial dvh fix for safari ([#643](https://github.com/whoz-oss/coday/issues/643))
- #643 threads always open, simplify sidenav component ([#643](https://github.com/whoz-oss/coday/issues/643))
- #643 threads always open, remove threads from expandedSections ([#643](https://github.com/whoz-oss/coday/issues/643))
- #643 sidenav thread list layout — collapsible settings, sticky header, proper scroll ([#644](https://github.com/whoz-oss/coday/pull/644), [#643](https://github.com/whoz-oss/coday/issues/643))

### ❤️ Thank You

- cetautomatix-coday
- m1
- Mathieu De Armey @mathieu-dearmey

## 0.103.5 (2026-03-25)

### 🩹 Fixes

- #508 prevent event loss with fast AI models via ReplaySubject bridge ([#649](https://github.com/whoz-oss/coday/pull/649), [#508](https://github.com/whoz-oss/coday/issues/508))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.103.4 (2026-03-25)

### 🩹 Fixes

- #648 stop microphone when sending a message ([#650](https://github.com/whoz-oss/coday/pull/650), [#648](https://github.com/whoz-oss/coday/issues/648))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.103.3 (2026-03-25)

### 🩹 Fixes

- #645 increase default cost limit from $2 to $10 ([#646](https://github.com/whoz-oss/coday/pull/646), [#645](https://github.com/whoz-oss/coday/issues/645))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.103.2 (2026-03-24)

### 🩹 Fixes

- adjust cloudflare header ([#641](https://github.com/whoz-oss/coday/pull/641))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.103.1 (2026-03-24)

### 🩹 Fixes

- #561 add inline OAuth authorization panel to avoid popup blocking ([#618](https://github.com/whoz-oss/coday/pull/618), [#561](https://github.com/whoz-oss/coday/issues/561))
- server build TS2532 on resolve-username parts[1] access ([#639](https://github.com/whoz-oss/coday/pull/639))

### ❤️ Thank You

- cetautomatix-coday
- m1
- mathieu_dearmey @mathieu-dearmey
- vincent.audibert

## 0.103.0 (2026-03-24)

### 🚀 Features

- #636 support Cloudflare Access JWT (CF_Authorization) for user identity in --auth mode ([#638](https://github.com/whoz-oss/coday/pull/638), [#636](https://github.com/whoz-oss/coday/issues/636))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.102.1 (2026-03-24)

### 🚀 Features

- adjust again GitHub tools and web dev tmux ([#635](https://github.com/whoz-oss/coday/pull/635))

### 🩹 Fixes

- mobile UX improvements — layout, sidenav, thread list, safe areas ([86561bb8](https://github.com/whoz-oss/coday/commit/86561bb8))
- thread list fully opaque background in light/dark theme ([119c9b34](https://github.com/whoz-oss/coday/commit/119c9b34))
- mobile UX improvements — layout, sidenav, thread list, safe areas ([#637](https://github.com/whoz-oss/coday/pull/637))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey
- vincent-audibert-whoz

## 0.102.0 (2026-03-24)

### 🚀 Features

- #620 user-initiated manual delegation command ([#630](https://github.com/whoz-oss/coday/pull/630), [#620](https://github.com/whoz-oss/coday/issues/620), [#619](https://github.com/whoz-oss/coday/issues/619))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.101.0 (2026-03-24)

### 🚀 Features

- #624 sub-threads created by delegations appear in conversation list ([#626](https://github.com/whoz-oss/coday/pull/626), [#624](https://github.com/whoz-oss/coday/issues/624))

### ❤️ Thank You

- cetautomatix-coday
- m1

## 0.100.0 (2026-03-24)

### 🚀 Features

- expose scripts to agents ([#627](https://github.com/whoz-oss/coday/pull/627))
- #622 multi-user thread UI ([#622](https://github.com/whoz-oss/coday/issues/622))
- #622 multi-user thread UI ([#628](https://github.com/whoz-oss/coday/pull/628), [#622](https://github.com/whoz-oss/coday/issues/622))
- **multi-user:** correct message alignment and authorship in shared threads ([bd8c243c](https://github.com/whoz-oss/coday/commit/bd8c243c))

### 🩹 Fixes

- #622 address PR review comments on multi-user thread UI ([#622](https://github.com/whoz-oss/coday/issues/622))
- #622 move fetchCurrentUser to thread-state guard ([#622](https://github.com/whoz-oss/coday/issues/622))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey
- vincent-audibert-whoz

## 0.99.0 (2026-03-23)

### 🚀 Features

- #585 async delegation support and worktree setup fix ([#611](https://github.com/whoz-oss/coday/pull/611), [#585](https://github.com/whoz-oss/coday/issues/585))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.98.0 (2026-03-22)

### 🚀 Features

- various UI mobile ([#609](https://github.com/whoz-oss/coday/pull/609))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.97.2 (2026-03-22)

### 🩹 Fixes

- send proper AnswerEvent with parentKey when replying to InviteEvent ([#612](https://github.com/whoz-oss/coday/pull/612))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.97.1 (2026-03-21)

### 🩹 Fixes

- #604 thread sharing — shared user cannot see or interact with thread ([#605](https://github.com/whoz-oss/coday/pull/605), [#604](https://github.com/whoz-oss/coday/issues/604))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey

## 0.97.0 (2026-03-20)

### 🚀 Features

- #596 per-project preview server with start/stop UI and idle aut… ([#598](https://github.com/whoz-oss/coday/pull/598), [#596](https://github.com/whoz-oss/coday/issues/596))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey

## 0.96.1 (2026-03-20)

### 🚀 Features

- #592 add setup.sh script with binary checks and frozen install ([#593](https://github.com/whoz-oss/coday/pull/593), [#592](https://github.com/whoz-oss/coday/issues/592))

### 🩹 Fixes

- prevent duplicate speech transcripts on Chrome mobile ([#597](https://github.com/whoz-oss/coday/pull/597))

### ❤️ Thank You

- m1
- vincent-audibert-whoz

## 0.96.0 (2026-03-19)

### 🚀 Features

- #590 user autocomplete for thread sharing with generic ds-autocomplete-input ([#590](https://github.com/whoz-oss/coday/issues/590))

### 🩹 Fixes

- #590 live refresh of participant list and share panel as drawer ([#590](https://github.com/whoz-oss/coday/issues/590))
- #590 remove low-value console.log statements per PR review ([#590](https://github.com/whoz-oss/coday/issues/590))

### ❤️ Thank You

- m1

## 0.95.0 (2026-03-19)

### 🚀 Features

- #571 thread-targeted delegation ([#571](https://github.com/whoz-oss/coday/issues/571))
- #571 add list_sub_threads tool and fix thread passthrough in allow-list wrapper ([#571](https://github.com/whoz-oss/coday/issues/571))
- #571 thread-targeted delegation ([#594](https://github.com/whoz-oss/coday/pull/594), [#571](https://github.com/whoz-oss/coday/issues/571))

### 🩹 Fixes

- #571 sharpen tool descriptions to prevent context re-injection on resumption ([#571](https://github.com/whoz-oss/coday/issues/571))
- #571 add threadId to delegation JSON schema ([#571](https://github.com/whoz-oss/coday/issues/571))
- #571 delegation header shows latest task on resumed threads ([#571](https://github.com/whoz-oss/coday/issues/571))
- #571 clarify that any agent can resume an existing sub-thread ([#571](https://github.com/whoz-oss/coday/issues/571))
- #571 prevent new thread creation when resuming with different agent ([#571](https://github.com/whoz-oss/coday/issues/571))

### ❤️ Thank You

- m1
- Mathieu De Armey @mathieu-dearmey

## 0.94.0 (2026-03-18)

### 🚀 Features

- #584 isolate worktree threads and migrate on removal ([#587](https://github.com/whoz-oss/coday/pull/587), [#584](https://github.com/whoz-oss/coday/issues/584))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.93.0 (2026-03-18)

### 🚀 Features

- #585 move PM agent to dedicated file with GIT_WORKTREE integration ([#586](https://github.com/whoz-oss/coday/pull/586), [#585](https://github.com/whoz-oss/coday/issues/585))
- #583 restrict worktree mutating commands in generic git tool ([#588](https://github.com/whoz-oss/coday/pull/588), [#583](https://github.com/whoz-oss/coday/issues/583))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.92.1 (2026-03-18)

### 🩹 Fixes

- #589 exclude no_username logs from per-user token usage in auth mode ([#589](https://github.com/whoz-oss/coday/issues/589))
- #589 exclude no_username logs from per-user token usage in auth mode ([#591](https://github.com/whoz-oss/coday/pull/591), [#589](https://github.com/whoz-oss/coday/issues/589))

### ❤️ Thank You

- Mathieu De Armey
- mathieu_dearmey

## 0.92.0 (2026-03-17)

### 🚀 Features

- #567 thread sharing UI and API ([#578](https://github.com/whoz-oss/coday/pull/578), [#567](https://github.com/whoz-oss/coday/issues/567))

### ❤️ Thank You

- Charles Monot @charles-monot-whoz
- m1

## 0.91.1 (2026-03-17)

### 🩹 Fixes

- project-level AI config ignored when no user-level config defined ([#580](https://github.com/whoz-oss/coday/pull/580))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.91.0 (2026-03-17)

### 🚀 Features

- #572 Git Worktree Tool ([#574](https://github.com/whoz-oss/coday/pull/574), [#572](https://github.com/whoz-oss/coday/issues/572))

### ❤️ Thank You

- mathieu_dearmey
- vincent-audibert-whoz

## 0.90.0 (2026-03-17)

### 🚀 Features

- #556 flexible mandatory docs — directory listing and glob patterns ([#558](https://github.com/whoz-oss/coday/pull/558), [#556](https://github.com/whoz-oss/coday/issues/556))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.89.1 (2026-03-17)

### 🩹 Fixes

- #576 add missing users field when updating thread cache ([#576](https://github.com/whoz-oss/coday/issues/576))
- #576 add missing users field when updating thread cache ([#577](https://github.com/whoz-oss/coday/pull/577), [#576](https://github.com/whoz-oss/coday/issues/576))

### ❤️ Thank You

- Mathieu De Armey
- mathieu_dearmey

## 0.89.0 (2026-03-17)

### 🚀 Features

- #563 thread access model — users field & shared ownership ([#563](https://github.com/whoz-oss/coday/issues/563))
- #563 thread access model — users field & shared ownership ([#569](https://github.com/whoz-oss/coday/pull/569), [#563](https://github.com/whoz-oss/coday/issues/563), [#567](https://github.com/whoz-oss/coday/issues/567), [#564](https://github.com/whoz-oss/coday/issues/564), [#565](https://github.com/whoz-oss/coday/issues/565), [#566](https://github.com/whoz-oss/coday/issues/566), [#568](https://github.com/whoz-oss/coday/issues/568))

### 🩹 Fixes

- #563 include users field in AiThread.serialize() output ([#563](https://github.com/whoz-oss/coday/issues/563))

### ❤️ Thank You

- Charles Monot @charles-monot-whoz
- m1

## 0.88.0 (2026-03-16)

### 🚀 Features

- update pnpm workspace to have fixed version ([#570](https://github.com/whoz-oss/coday/pull/570))

### ❤️ Thank You

- Charles Monot @charles-monot-whoz

## 0.87.0 (2026-03-16)

### 🚀 Features

- parallel delegation with inline sub-threads ([0811f443](https://github.com/whoz-oss/coday/commit/0811f443))
- load subThread content when uncollapsing ([50ba2dae](https://github.com/whoz-oss/coday/commit/50ba2dae))
- pass thread explicitly to delegate tool via ToolSet.run(), removing broken threadStack ([4c6e5d3e](https://github.com/whoz-oss/coday/commit/4c6e5d3e))
- removing broken threadStack; bump stackDepth to 10; remove unused forkedThreads Map ([af83b0c1](https://github.com/whoz-oss/coday/commit/af83b0c1))
- WZ-30688 namespace registry ([#546](https://github.com/whoz-oss/coday/pull/546))
- update lock file ([66c27664](https://github.com/whoz-oss/coday/commit/66c27664))

### ❤️ Thank You

- Charles Monot @charles-monot-whoz
- thomas.martin @thomasmartin-whoz
- vincent-audibert-whoz

## 0.86.0 (2026-03-12)

### 🚀 Features

- add free text option on agent choices ([#550](https://github.com/whoz-oss/coday/pull/550))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.85.0 (2026-03-12)

### 🚀 Features

- #551 token usage UI cost formatting ($, 2 decimals) + back-to-project logo button ([#551](https://github.com/whoz-oss/coday/issues/551))
- #551 filter token usage by username (multi-user support) ([#551](https://github.com/whoz-oss/coday/issues/551))
- #551 format token usage cost in UI and add back-button navigation ([#551](https://github.com/whoz-oss/coday/issues/551))
- #551 token usage dashboard ([#552](https://github.com/whoz-oss/coday/pull/552), [#551](https://github.com/whoz-oss/coday/issues/551))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.84.0 (2026-03-12)

### 🚀 Features

- expand Basecamp integration with forwards, cards and factory fix ([#549](https://github.com/whoz-oss/coday/pull/549))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.83.0 (2026-03-11)

### 🚀 Features

- WZ-28667: single responsability for case runtime ([#541](https://github.com/whoz-oss/coday/pull/541))
- display send timestamp on user messages in chat ([#547](https://github.com/whoz-oss/coday/pull/547))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz
- vincent-audibert-whoz

## 0.82.0 (2026-03-10)

### 🚀 Features

- #375 add THREADS integration ([#544](https://github.com/whoz-oss/coday/pull/544), [#375](https://github.com/whoz-oss/coday/issues/375))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.81.0 (2026-03-10)

### 🚀 Features

- #444 generic HTTP integration with OAuth2 and declarative endpoints ([#526](https://github.com/whoz-oss/coday/pull/526), [#444](https://github.com/whoz-oss/coday/issues/444))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.80.1 (2026-03-10)

### 🚀 Features

- wz-28725: fix tool param discovery and call ([#534](https://github.com/whoz-oss/coday/pull/534))

### 🩹 Fixes

- improve a little the prompt form following feedbacks ([#543](https://github.com/whoz-oss/coday/pull/543))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz
- vincent-audibert-whoz

## 0.80.0 (2026-02-27)

### 🚀 Features

- wz-28725: tool execute ([#531](https://github.com/whoz-oss/coday/pull/531))
- wz-28719 simple agentos chat in coday ([#533](https://github.com/whoz-oss/coday/pull/533), [#480](https://github.com/whoz-oss/coday/issues/480))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz
- vincent-audibert-whoz

## 0.79.2 (2026-02-26)

### 🩹 Fixes

- searchFiles fileName-only uses ripgrep instead of glob to prevent timeout ([#532](https://github.com/whoz-oss/coday/pull/532))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.79.1 (2026-02-26)

### 🚀 Features

- #481 setup springdoc openapi spec generation for agentos-service ([#525](https://github.com/whoz-oss/coday/pull/525), [#481](https://github.com/whoz-oss/coday/issues/481))
- wz-28725: Ai model registry ([#515](https://github.com/whoz-oss/coday/pull/515))

### 🩹 Fixes

- remove inexistent build targets from client build-angular dependsOn ([#528](https://github.com/whoz-oss/coday/pull/528))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz
- vincent-audibert-whoz

## 0.79.0 (2026-02-26)

### 🚀 Features

- #480 front-end route and component structure for AgentOS ([#524](https://github.com/whoz-oss/coday/pull/524), [#480](https://github.com/whoz-oss/coday/issues/480))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.78.0 (2026-02-25)

### 🚀 Features

- #444 handle integrations by name and type ([#517](https://github.com/whoz-oss/coday/pull/517), [#444](https://github.com/whoz-oss/coday/issues/444))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.77.0 (2026-02-25)

### 🚀 Features

- #443 agent editor ([#513](https://github.com/whoz-oss/coday/pull/513), [#443](https://github.com/whoz-oss/coday/issues/443))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.76.0 (2026-02-25)

### 🚀 Features

- #520 propagate stop signal and handle interrupted delegations ([#521](https://github.com/whoz-oss/coday/pull/521), [#520](https://github.com/whoz-oss/coday/issues/520))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.75.0 (2026-02-25)

### 🚀 Features

- wz-28725: KLogging for filesystem plugin ([b736345](https://github.com/whoz-oss/coday/commit/b736345))
- wz-28725: KLogging for datetime plugin ([7c68553](https://github.com/whoz-oss/coday/commit/7c68553))
- wz-28725: postman collection for cases endpoints ([bab724a](https://github.com/whoz-oss/coday/commit/bab724a))
- wz-28725: build plugins before running agentOS ([940d1c6](https://github.com/whoz-oss/coday/commit/940d1c6))
- wz-28725: build plugins before running agentOS ([#507](https://github.com/whoz-oss/coday/pull/507))
- wz-28725: KLogging for plugins ([#506](https://github.com/whoz-oss/coday/pull/506))
- #482 add Frontay frontend agent, split Runnay into Nxay/Gradlay ([#523](https://github.com/whoz-oss/coday/pull/523), [#482](https://github.com/whoz-oss/coday/issues/482))
- #391 better file tools ([#522](https://github.com/whoz-oss/coday/pull/522), [#391](https://github.com/whoz-oss/coday/issues/391))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz
- thomas.martin @thomasmartin-whoz
- vincent-audibert-whoz

## 0.74.0 (2026-02-19)

### 🚀 Features

- #485 multi agent role and tool tagging ([#510](https://github.com/whoz-oss/coday/pull/510), [#485](https://github.com/whoz-oss/coday/issues/485))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.73.0 (2026-02-19)

### 🚀 Features

- wz 28719 move aiprovider examples again ([#509](https://github.com/whoz-oss/coday/pull/509))
- voice toggle mode ([#512](https://github.com/whoz-oss/coday/pull/512))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.72.0 (2026-02-19)

### 🚀 Features

- wz-28725: Tool registry system ([5c0cc08](https://github.com/whoz-oss/coday/commit/5c0cc08))
- wz-28725: Fix Ai provider package mismatch ([cf943f8](https://github.com/whoz-oss/coday/commit/cf943f8))
- wz-28725: PR review ([faac40b](https://github.com/whoz-oss/coday/commit/faac40b))
- wz-28725:  Move ToolOutput to agentos-service module ([dfa5897](https://github.com/whoz-oss/coday/commit/dfa5897))
- #483 add Runnay task runner agent and delegate from Archay and Dev ([#502](https://github.com/whoz-oss/coday/pull/502), [#483](https://github.com/whoz-oss/coday/issues/483))
- wz-28725: PR review ([422bd08](https://github.com/whoz-oss/coday/commit/422bd08))
- wz-28719 move default aiProvider definitions as examples ([#504](https://github.com/whoz-oss/coday/pull/504))
- #484 add Daemonay agent and its tools ([#503](https://github.com/whoz-oss/coday/pull/503), [#484](https://github.com/whoz-oss/coday/issues/484))

### 🩹 Fixes

- **agentos-datetime-plugin:** remove use nx/gradle in project.json ([bf47743](https://github.com/whoz-oss/coday/commit/bf47743))

### ❤️ Thank You

- thomas.martin @thomasmartin-whoz
- vincent-audibert-whoz
- vincent.couturier @vincent-couturier-whoz

## 0.71.1 (2026-02-18)

### 🚀 Features

- wz-28719 port case and caseEvent controllers ([#497](https://github.com/whoz-oss/coday/pull/497))

### 🩹 Fixes

- prompt service resolves project path dynamically via project service ([#499](https://github.com/whoz-oss/coday/pull/499))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.71.0 (2026-02-18)

### 🚀 Features

- #476 builtin system prompts ([#478](https://github.com/whoz-oss/coday/pull/478), [#476](https://github.com/whoz-oss/coday/issues/476))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.70.0 (2026-02-18)

### 🚀 Features

- update AI model definitions to latest versions (Anthropic 4.6, Google Gemini 3, OpenAI GPT-5.2) ([#496](https://github.com/whoz-oss/coday/pull/496))

### 🩹 Fixes

- setup-node in publish-sdk for release workflow ([5a9b2ca](https://github.com/whoz-oss/coday/commit/5a9b2ca))
- add pnpm install in publish-sdk release workflow ([3479c9f](https://github.com/whoz-oss/coday/commit/3479c9f))
- use GITHUB_TOKEN for publish sdk ([ac53620](https://github.com/whoz-oss/coday/commit/ac53620))
- remove --prod on publish-sdk for pnpm install ([d3135ee](https://github.com/whoz-oss/coday/commit/d3135ee))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz
- vincent-audibert-whoz

## 0.69.2 (2026-02-17)

### 🩹 Fixes

- auto-create prompts directory when saving prompt with project source ([#475](https://github.com/whoz-oss/coday/pull/475))
- **publish-sdk:** #371 add missed needs condition on publish-sdk job ([#371](https://github.com/whoz-oss/coday/issues/371))
- **publish-sdk:** #371 change test in order to force build and test sdk publishing during release ([#371](https://github.com/whoz-oss/coday/issues/371))

### ❤️ Thank You

- vincent-audibert-whoz
- vincent.couturier

## 0.69.1 (2026-02-16)

### 🩹 Fixes

- scheduler routes 404 in production mode ([#473](https://github.com/whoz-oss/coday/pull/473))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.69.0 (2026-02-16)

### 🚀 Features

- #411 Scheduled Tasks with interval-based scheduling and per-project webhooks ([#453](https://github.com/whoz-oss/coday/pull/453), [#411](https://github.com/whoz-oss/coday/issues/411))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.68.3 (2026-02-13)

### 🚀 Features

- porting agentos poc core ([#449](https://github.com/whoz-oss/coday/pull/449))

### 🩹 Fixes

- #469 preserve @agentName in user messages ([#471](https://github.com/whoz-oss/coday/pull/471), [#469](https://github.com/whoz-oss/coday/issues/469))

### ❤️ Thank You

- thomas.martin @thomasmartin-whoz
- vincent-audibert-whoz

## 0.68.2 (2026-02-10)

### 🩹 Fixes

- user config path and first message ([#465](https://github.com/whoz-oss/coday/pull/465))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.68.1 (2026-02-10)

### 🩹 Fixes

- file dates in exchange area ([#464](https://github.com/whoz-oss/coday/pull/464))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.68.0 (2026-02-09)

### 🚀 Features

- save also invite and answers events ([#463](https://github.com/whoz-oss/coday/pull/463))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.67.0 (2026-02-09)

### 🚀 Features

- change choice for button list ([#462](https://github.com/whoz-oss/coday/pull/462))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.66.2 (2026-02-06)

### 🩹 Fixes

- remove tools pre-init ([#461](https://github.com/whoz-oss/coday/pull/461))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.66.1 (2026-02-06)

### 🚀 Features

- wz-28668: max tokens parameter for anthropic models ([e7ae5d9](https://github.com/whoz-oss/coday/commit/e7ae5d9))
- wz-28668: remove vllm url ([97f588f](https://github.com/whoz-oss/coday/commit/97f588f))
- wz-28668: max tokens parameter for anthropic models ([#457](https://github.com/whoz-oss/coday/pull/457))

### 🩹 Fixes

- delegation through proper js function injection ([#460](https://github.com/whoz-oss/coday/pull/460))

### ❤️ Thank You

- Thomas MARTIN @thomasmartin-whoz
- thomas.martin @thomasmartin-whoz
- vincent-audibert-whoz

## 0.66.0 (2026-02-05)

### 🚀 Features

- wz-28668: add minimal unit test to SDK ([ef877c1](https://github.com/whoz-oss/coday/commit/ef877c1))
- wz-28668: use kotests for unit tests ([893a2a2](https://github.com/whoz-oss/coday/commit/893a2a2))
- wz-28668: move package to whoz-oss ([7b24905](https://github.com/whoz-oss/coday/commit/7b24905))
- wz-28668: annotation processing with kapt to generate extensions.idx file ([23c1779](https://github.com/whoz-oss/coday/commit/23c1779))
- wz-28668: restore more detailed README.md ([030320a](https://github.com/whoz-oss/coday/commit/030320a))
- wz-28668: PR review ([bc13be2](https://github.com/whoz-oss/coday/commit/bc13be2))
- add upload file button ([#454](https://github.com/whoz-oss/coday/pull/454))
- **agentos:** add logs and fix test ([b4a67f5](https://github.com/whoz-oss/coday/commit/b4a67f5))
- **agentos:** fix add absolute path of plugins folder in log message ([6c8eea7](https://github.com/whoz-oss/coday/commit/6c8eea7))
- **agentos:** add AgentOSApplication.xml configuration ([d97b8a9](https://github.com/whoz-oss/coday/commit/d97b8a9))

### ❤️ Thank You

- thomas.martin @thomasmartin-whoz
- vincent-audibert-whoz
- vincent.couturier @vincent-couturier-whoz

## 0.65.0 (2026-02-03)

### 🚀 Features

- add clipboard paste support for all file types ([5aa4c4d](https://github.com/whoz-oss/coday/commit/5aa4c4d))
- add clipboard paste support for all file types ([#451](https://github.com/whoz-oss/coday/pull/451), [#450](https://github.com/whoz-oss/coday/issues/450))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey

## 0.64.0 (2026-02-03)

### 🚀 Features

- add `clean` to git danger keywords ([#448](https://github.com/whoz-oss/coday/pull/448))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.63.3 (2026-01-30)

### 🩹 Fixes

- client package configuration to allow publish ([dbd2ab8](https://github.com/whoz-oss/coday/commit/dbd2ab8))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.63.2 (2026-01-30)

### 🩹 Fixes

- put back fix for openai dependency ([fdb3d59](https://github.com/whoz-oss/coday/commit/fdb3d59))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.63.1 (2026-01-30)

### 🩹 Fixes

- force release (remove update for lockfile) ([aabb4b6](https://github.com/whoz-oss/coday/commit/aabb4b6))
- force release (exclude web from pnpm workspace) ([25c9681](https://github.com/whoz-oss/coday/commit/25c9681))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.63.0 (2026-01-30)

### 🚀 Features

- force release ([e13216e](https://github.com/whoz-oss/coday/commit/e13216e))
- force release (with fix for lockfile) ([a368cb9](https://github.com/whoz-oss/coday/commit/a368cb9))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.62.0 (2026-01-29)

### 🚀 Features

- raise file tools limits ([#446](https://github.com/whoz-oss/coday/pull/446))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.61.2 (2026-01-28)

### 🩹 Fixes

- deep link navigation to project URLs ([#441](https://github.com/whoz-oss/coday/issues/441))
- deep link navigation to project URLs ([#442](https://github.com/whoz-oss/coday/pull/442), [#441](https://github.com/whoz-oss/coday/issues/441), [#123](https://github.com/whoz-oss/coday/issues/123))
- add page parameter to go over the 15 first ones ([#445](https://github.com/whoz-oss/coday/pull/445))

### ❤️ Thank You

- Mathieu De Armey @mathieu-dearmey
- mathieu_dearmey @mathieu-dearmey
- vincent-audibert-whoz

## 0.61.1 (2026-01-22)

### 🩹 Fixes

- #439 handle malformed URI in PDF text extraction ([#440](https://github.com/whoz-oss/coday/pull/440), [#439](https://github.com/whoz-oss/coday/issues/439))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.61.0 (2026-01-19)

### 🚀 Features

- #412 Add get_context_info core tool with conversation URL ([#437](https://github.com/whoz-oss/coday/pull/437), [#412](https://github.com/whoz-oss/coday/issues/412))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.60.0 (2026-01-19)

### 🚀 Features

- move agent agnostic slack guidelines to tool description ([#438](https://github.com/whoz-oss/coday/pull/438))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.59.0 (2026-01-15)

### 🚀 Features

- update openai dependency ([b4229e2](https://github.com/whoz-oss/coday/commit/b4229e2))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.58.1 (2026-01-15)

### 🚀 Features

- **agentos:** ensure publishing of agent-os sdk during release action ([#429](https://github.com/whoz-oss/coday/pull/429))

### 🩹 Fixes

- better merge of project and user config level for integrations ([#435](https://github.com/whoz-oss/coday/pull/435))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz
- vincent-audibert-whoz

## 0.58.0 (2026-01-13)

### 🚀 Features

- #394 Add Basecamp integration with OAuth2 ([#395](https://github.com/whoz-oss/coday/pull/395), [#394](https://github.com/whoz-oss/coday/issues/394))
- **agentos:** issue 371 simplify documentation ([3a09861](https://github.com/whoz-oss/coday/commit/3a09861))
- **agentos:** issue #371 simplify documentation ([#420](https://github.com/whoz-oss/coday/pull/420), [#371](https://github.com/whoz-oss/coday/issues/371))

### ❤️ Thank You

- Vincent Couturier - Whoz @vincent-couturier-whoz
- vincent-audibert-whoz
- vincent.couturier @vincent-couturier-whoz

## 0.57.1 (2025-12-22)

### 🩹 Fixes

- #404 ensure Coday agent is always available in fly projects ([#409](https://github.com/whoz-oss/coday/pull/409), [#404](https://github.com/whoz-oss/coday/issues/404), [#408](https://github.com/whoz-oss/coday/issues/408))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.57.0 (2025-12-19)

### 🚀 Features

- #388 mcp pooled instances ([#397](https://github.com/whoz-oss/coday/pull/397), [#388](https://github.com/whoz-oss/coday/issues/388))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.56.0 (2025-12-19)

### 🚀 Features

- #400 pause auto-scroll when user scrolls during streaming ([#407](https://github.com/whoz-oss/coday/pull/407), [#400](https://github.com/whoz-oss/coday/issues/400))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.55.4 (2025-12-18)

### 🩹 Fixes

- #399 delete thread files directory during automatic cleanup ([#401](https://github.com/whoz-oss/coday/pull/401), [#399](https://github.com/whoz-oss/coday/issues/399))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.55.3 (2025-12-18)

### 🩹 Fixes

- #382 thread name not updating in frontend list ([#402](https://github.com/whoz-oss/coday/pull/402), [#382](https://github.com/whoz-oss/coday/issues/382))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.55.2 (2025-12-18)

### 🩹 Fixes

- #383 render streaming text as markdown ([#387](https://github.com/whoz-oss/coday/pull/387), [#383](https://github.com/whoz-oss/coday/issues/383))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.55.1 (2025-12-17)

### 🩹 Fixes

- #382 thread list cache with incremental updates ([#386](https://github.com/whoz-oss/coday/pull/386), [#382](https://github.com/whoz-oss/coday/issues/382))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.55.0 (2025-12-16)

### 🚀 Features

- issue 381 slack integration ([#384](https://github.com/whoz-oss/coday/pull/384), [#381](https://github.com/whoz-oss/coday/issues/381))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.54.0 (2025-12-16)

### 🚀 Features

- #309 Add Plan Mode with plan and execute-plan prompt chains ([#316](https://github.com/whoz-oss/coday/pull/316), [#309](https://github.com/whoz-oss/coday/issues/309))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.53.1 (2025-12-16)

### 🩹 Fixes

- avoid excessive notifications of agent completion #378 ([#378](https://github.com/whoz-oss/coday/issues/378))
- avoid excessive notifications of agent completion #378 ([#392](https://github.com/whoz-oss/coday/pull/392), [#378](https://github.com/whoz-oss/coday/issues/378))

### ❤️ Thank You

- Benoit Averty @BenoitAvertyWhoz
- BenoitAvertyWhoz @BenoitAvertyWhoz

## 0.53.0 (2025-12-15)

### 🚀 Features

- #378 allow the user to be notified when the agent finished a task or requests input ([#378](https://github.com/whoz-oss/coday/issues/378))

### ❤️ Thank You

- Benoit Averty @BenoitAvertyWhoz

## 0.52.0 (2025-12-10)

### 🚀 Features

- #366 implement streaming for OpenAI client ([#374](https://github.com/whoz-oss/coday/pull/374), [#366](https://github.com/whoz-oss/coday/issues/366))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.51.1 (2025-12-10)

### 🩹 Fixes

- #372 MCP process cleanup with manual kill fallback ([#373](https://github.com/whoz-oss/coday/pull/373), [#372](https://github.com/whoz-oss/coday/issues/372))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.51.0 (2025-12-02)

### 🚀 Features

- #361 add clean context mode for delegate tool ([#364](https://github.com/whoz-oss/coday/pull/364), [#361](https://github.com/whoz-oss/coday/issues/361))
- #365 add new thread FAB button below hamburger menu ([#367](https://github.com/whoz-oss/coday/pull/367), [#365](https://github.com/whoz-oss/coday/issues/365))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.50.1 (2025-12-02)

### 🩹 Fixes

- #359 OpenAI thread auto-naming and compaction improvements ([#363](https://github.com/whoz-oss/coday/pull/363), [#359](https://github.com/whoz-oss/coday/issues/359))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.50.0 (2025-12-01)

### 🚀 Features

- #251 Zendesk integration ([#355](https://github.com/whoz-oss/coday/pull/355), [#251](https://github.com/whoz-oss/coday/issues/251))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.49.0 (2025-11-28)

### 🚀 Features

- #345 Virtual agents from AI models for easy model selection ([#352](https://github.com/whoz-oss/coday/pull/352), [#345](https://github.com/whoz-oss/coday/issues/345))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.48.1 (2025-11-28)

### 🩹 Fixes

- #347 playwright screenshot ([#348](https://github.com/whoz-oss/coday/pull/348), [#347](https://github.com/whoz-oss/coday/issues/347))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.48.0 (2025-11-28)

### 🚀 Features

- update default AI models to November 2024 releases ([#353](https://github.com/whoz-oss/coday/pull/353))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.47.1 (2025-11-28)

### 🩹 Fixes

- #350 extend drag'n drop to file exchange drawer ([#351](https://github.com/whoz-oss/coday/pull/351), [#350](https://github.com/whoz-oss/coday/issues/350))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.47.0 (2025-11-18)

### 🚀 Features

- #337 switch create jira issue tool to jira v2 API that natively support Wiki Markup ([#337](https://github.com/whoz-oss/coday/issues/337))
- #337 switch create jira issue tool to jira v2 API that natively… ([#338](https://github.com/whoz-oss/coday/pull/338), [#337](https://github.com/whoz-oss/coday/issues/337))

### ❤️ Thank You

- Charles Monot @charles-monot-whoz

## 0.46.1 (2025-11-17)

### 🩹 Fixes

- #335 increase number of stack depth of threads for delegation ([#335](https://github.com/whoz-oss/coday/issues/335))
- #335 increase number of stack depth of threads for delegation ([#336](https://github.com/whoz-oss/coday/pull/336), [#335](https://github.com/whoz-oss/coday/issues/335))

### ❤️ Thank You

- Charles Monot @charles-monot-whoz

## 0.46.0 (2025-11-12)

### 🚀 Features

- #312 file content viewer with format-specific rendering ([#332](https://github.com/whoz-oss/coday/pull/332), [#312](https://github.com/whoz-oss/coday/issues/312))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.45.0 (2025-11-12)

### 🚀 Features

- #313 Add temperature and maxOutputTokens parameters to models and agents ([#331](https://github.com/whoz-oss/coday/pull/331), [#313](https://github.com/whoz-oss/coday/issues/313))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.44.0 (2025-11-07)

### 🚀 Features

- #317 Agent autocomplete with @ trigger ([#328](https://github.com/whoz-oss/coday/pull/328), [#317](https://github.com/whoz-oss/coday/issues/317))
- #322 add download all files button in exchange drawer ([#323](https://github.com/whoz-oss/coday/pull/323), [#322](https://github.com/whoz-oss/coday/issues/322))

### 🩹 Fixes

- #324 uniform streaming message style with assistant message ([#326](https://github.com/whoz-oss/coday/pull/326), [#324](https://github.com/whoz-oss/coday/issues/324))
- #320 correct text color in dark mode when OS is in light mode ([#325](https://github.com/whoz-oss/coday/pull/325), [#320](https://github.com/whoz-oss/coday/issues/320))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.43.1 (2025-11-06)

### 🩹 Fixes

- #281 convert Windows paths to file:// URLs for ESM imports ([#321](https://github.com/whoz-oss/coday/pull/321), [#281](https://github.com/whoz-oss/coday/issues/281))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.43.0 (2025-11-06)

### 🚀 Features

- #307 Add streaming API support for Anthropic client ([#311](https://github.com/whoz-oss/coday/pull/311), [#307](https://github.com/whoz-oss/coday/issues/307))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.42.1 (2025-11-06)

### 🩹 Fixes

- add missing server dep ([#319](https://github.com/whoz-oss/coday/pull/319))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.42.0 (2025-11-06)

### 🚀 Features

- enable thread rename in thread list ([#318](https://github.com/whoz-oss/coday/pull/318))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.41.5 (2025-11-04)

### 🩹 Fixes

- bump angular build thresholds ([#308](https://github.com/whoz-oss/coday/pull/308))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.41.4 (2025-11-04)

### 🩹 Fixes

- handle raw confluence output with turndown + light bump in max tokens of Anthropic ([#305](https://github.com/whoz-oss/coday/pull/305), [#287](https://github.com/whoz-oss/coday/issues/287))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.41.3 (2025-11-04)

### 🩹 Fixes

- allow send empty for rare cases ([#303](https://github.com/whoz-oss/coday/pull/303))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.41.2 (2025-11-02)

### 🩹 Fixes

- resolve double path issue in listFilesAndDirectories ([#300](https://github.com/whoz-oss/coday/pull/300), [#302](https://github.com/whoz-oss/coday/pull/302))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.41.1 (2025-10-31)

### 🩹 Fixes

- #297 prevent server from running with system/service usernames ([#298](https://github.com/whoz-oss/coday/pull/298), [#297](https://github.com/whoz-oss/coday/issues/297))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.41.0 (2025-10-31)

### 🚀 Features

- #282 open external links in new tab with icon and aria-label ([#294](https://github.com/whoz-oss/coday/pull/294), [#282](https://github.com/whoz-oss/coday/issues/282))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.40.1 (2025-10-31)

### 🩹 Fixes

- manage coday_project option over others ([#296](https://github.com/whoz-oss/coday/pull/296))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.40.0 (2025-10-31)

### 🚀 Features

- #264 invert auth option from --no_auth to --auth ([#292](https://github.com/whoz-oss/coday/pull/292), [#264](https://github.com/whoz-oss/coday/issues/264))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.39.0 (2025-10-31)

### 🚀 Features

- #143 file upload download per thread ([#293](https://github.com/whoz-oss/coday/pull/293), [#143](https://github.com/whoz-oss/coday/issues/143))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.38.2 (2025-10-30)

### 🚀 Features

- **jira:** create dedicated function for adding internal notes ([209d912](https://github.com/whoz-oss/coday/commit/209d912))
- **jira:** create dedicated function for adding internal notes ([#286](https://github.com/whoz-oss/coday/pull/286))

### 🩹 Fixes

- anthropic and gemini client default creation on the fly ([#291](https://github.com/whoz-oss/coday/pull/291), [#265](https://github.com/whoz-oss/coday/issues/265))

### ❤️ Thank You

- Charles Monot @charles-monot-whoz
- vincent-audibert-whoz

## 0.38.1 (2025-10-29)

### 🩹 Fixes

- thread icons ([#290](https://github.com/whoz-oss/coday/pull/290))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.38.0 (2025-10-29)

### 🚀 Features

- volatile project and auto-detect LLM api keys ([#288](https://github.com/whoz-oss/coday/pull/288), [#264](https://github.com/whoz-oss/coday/issues/264))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.37.0 (2025-10-29)

### 🚀 Features

- star threads to highlight and preserve ([#289](https://github.com/whoz-oss/coday/pull/289))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.36.0 (2025-10-29)

### 🚀 Features

- #149 summary events ([#260](https://github.com/whoz-oss/coday/pull/260), [#149](https://github.com/whoz-oss/coday/issues/149))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.35.5 (2025-10-26)

### 🩹 Fixes

- production routing #2 ([#2](https://github.com/whoz-oss/coday/issues/2))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.35.4 (2025-10-26)

### 🩹 Fixes

- production routing ([609acc6](https://github.com/whoz-oss/coday/commit/609acc6))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.35.3 (2025-10-26)

### 🩹 Fixes

- tentative desktop routing fix #2 ([#2](https://github.com/whoz-oss/coday/issues/2))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.35.2 (2025-10-26)

### 🩹 Fixes

- tentative desktop routing fix ([be31243](https://github.com/whoz-oss/coday/commit/be31243))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.35.1 (2025-10-26)

### 🩹 Fixes

- desktop release version management ([744f619](https://github.com/whoz-oss/coday/commit/744f619))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.35.0 (2025-10-26)

### 🚀 Features

- add electron ([#283](https://github.com/whoz-oss/coday/pull/283))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.34.2 (2025-10-22)

### 🩹 Fixes

- unselect current thread when starting new thread ([fec8cf4](https://github.com/whoz-oss/coday/commit/fec8cf4))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.34.1 (2025-10-22)

### 🩹 Fixes

- server url ([a5ec969](https://github.com/whoz-oss/coday/commit/a5ec969))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.34.0 (2025-10-22)

### 🚀 Features

- sidenav with one scrollbar only, various improvements on threads and project opening ([1f35b93](https://github.com/whoz-oss/coday/commit/1f35b93))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.33.1 (2025-10-22)

### 🩹 Fixes

- small ui fixes in sidenav & thinking mode ([0ffeb4f](https://github.com/whoz-oss/coday/commit/0ffeb4f))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.33.0 (2025-10-22)

### 🚀 Features

- rewrite internal Coday API around project/thread ([#279](https://github.com/whoz-oss/coday/pull/279))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.32.1 (2025-10-21)

### 🩹 Fixes

- allow atlassian tool to load mcp ([a73dac0](https://github.com/whoz-oss/coday/commit/a73dac0))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.32.0 (2025-10-19)

### 🚀 Features

- make coday-web only depends on its dependencies ([ffbaa0f](https://github.com/whoz-oss/coday/commit/ffbaa0f))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.31.0 (2025-10-19)

### 🚀 Features

- add thinking loader ([df91e03](https://github.com/whoz-oss/coday/commit/df91e03))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.30.0 (2025-10-19)

### 🚀 Features

- handle sidenav open/close preferences, add loader on sidenav when loading project ([91b0bbf](https://github.com/whoz-oss/coday/commit/91b0bbf))
- add search in threads ([a55f394](https://github.com/whoz-oss/coday/commit/a55f394))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.29.5 (2025-10-18)

### 🩹 Fixes

- switch starting message to processing request ([649573b](https://github.com/whoz-oss/coday/commit/649573b))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.29.4 (2025-10-18)

### 🩹 Fixes

- release client and server for the first time ([1b8f834](https://github.com/whoz-oss/coday/commit/1b8f834))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.29.3 (2025-10-18)

### 🩹 Fixes

- release client and server for the first time ([4b809f1](https://github.com/whoz-oss/coday/commit/4b809f1))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.29.2 (2025-10-18)

### 🩹 Fixes

- release client and server for the first time ([49702aa](https://github.com/whoz-oss/coday/commit/49702aa))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.29.1 (2025-10-18)

This was a version bump only, there were no code changes.

## 0.29.0 (2025-10-18)

This was a version bump only, there were no code changes.

## 0.28.0 (2025-10-18)

### 🚀 Features

- separated packages for client, server & web ([fa2edad](https://github.com/whoz-oss/coday/commit/fa2edad))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.27.0 (2025-10-18)

### 🚀 Features

- ui improvements ([d873cec](https://github.com/whoz-oss/coday/commit/d873cec))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.26.0 (2025-10-17)

### 🚀 Features

- add package.json to client's project so it is detected for release process ([fd648bf](https://github.com/whoz-oss/coday/commit/fd648bf))

### 🩹 Fixes

- session state to block during initialization phase ([be6f73d](https://github.com/whoz-oss/coday/commit/be6f73d))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.8 (2025-10-17)

### 🩹 Fixes

- add username in the log for undefined thread ([4c45edc](https://github.com/whoz-oss/coday/commit/4c45edc))
- tentative fix to temporarily remove atlassian from available mcp ([d378a9a](https://github.com/whoz-oss/coday/commit/d378a9a))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.7 (2025-10-17)

### 🩹 Fixes

- tentative fix for windows #3 ([#3](https://github.com/whoz-oss/coday/issues/3))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.6 (2025-10-17)

### 🩹 Fixes

- tentative fix for windows #2 ([#2](https://github.com/whoz-oss/coday/issues/2))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.5 (2025-10-17)

### 🩹 Fixes

- tentative fix for windows ([da95a4d](https://github.com/whoz-oss/coday/commit/da95a4d))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.4 (2025-10-17)

### 🩹 Fixes

- nx release ([4a11178](https://github.com/whoz-oss/coday/commit/4a11178))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.3 (2025-10-17)

### 🩹 Fixes

- release github workflow ([0590356](https://github.com/whoz-oss/coday/commit/0590356))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.2 (2025-10-17)

### 🩹 Fixes

- release github workflow ([41df6eb](https://github.com/whoz-oss/coday/commit/41df6eb))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.1 (2025-10-17)

### 🩹 Fixes

- release workflow ([b9ac822](https://github.com/whoz-oss/coday/commit/b9ac822))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.25.0 (2025-10-17)

### 🚀 Features

- change context actions design + fix release process ([80c7a65](https://github.com/whoz-oss/coday/commit/80c7a65))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.24.0 (2025-10-17)

### 🚀 Features

- release + welcome message ([244016e](https://github.com/whoz-oss/coday/commit/244016e))
- thinking placeholder + hide technical messages ([18a600f](https://github.com/whoz-oss/coday/commit/18a600f))
- thinking  phrases ([4960a1a](https://github.com/whoz-oss/coday/commit/4960a1a))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.23.0 (2025-10-17)

### 🚀 Features

- ui-glass ([#278](https://github.com/whoz-oss/coday/pull/278))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz

## 0.22.0 (2025-10-15)

### 🚀 Features

- add full debug mode + automate release process ([#277](https://github.com/whoz-oss/coday/pull/277))

### ❤️ Thank You

- Vincent Palita @vincent-palita-whoz



## 0.21.0 (2025-10-14)
- #268 switch to tsx ([#272](https://github.com/whoz-oss/coday/pull/272), [#273](https://github.com/whoz-oss/coday/issues/273))

## 0.20.0 (2025-10-14)

### 🚀 Features

- #254 implement context menu for message actions ([#256](https://github.com/whoz-oss/coday/pull/256), [#254](https://github.com/whoz-oss/coday/issues/254))
- #236 UI editable config ([#237](https://github.com/whoz-oss/coday/pull/237), [#236](https://github.com/whoz-oss/coday/issues/236))
- print css ([#253](https://github.com/whoz-oss/coday/pull/253))
- #236 Webhook Management UI - Phase 1 ([#257](https://github.com/whoz-oss/coday/pull/257), [#236](https://github.com/whoz-oss/coday/issues/236))

### 🩹 Fixes

- #261 disable heartbeat for webhook clients ([#262](https://github.com/whoz-oss/coday/pull/262), [#261](https://github.com/whoz-oss/coday/issues/261))

### ❤️ Thank You

- Thomas SAN ANDRES - Whoz @tsanandres
- vincent-audibert-whoz



## 0.18.8 (2025-10-07)

### 🩹 Fixes

- catch exception on root startCoday ([#247](https://github.com/whoz-oss/coday/pull/247))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.18.7 (2025-10-06)

### 🩹 Fixes

- catch more observable and timeout errors ([#241](https://github.com/whoz-oss/coday/pull/241), [#163](https://github.com/whoz-oss/coday/issues/163))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.18.6 (2025-10-06)

### 🩹 Fixes

- #149 add aiThread compaction robustness around too long tool responses ([#238](https://github.com/whoz-oss/coday/pull/238), [#149](https://github.com/whoz-oss/coday/issues/149))
- add error catching for `No element in sequence` ([#239](https://github.com/whoz-oss/coday/pull/239), [#163](https://github.com/whoz-oss/coday/issues/163))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.18.5 (2025-10-03)

### 🩹 Fixes

- #233 handle process specific exceptions ([#234](https://github.com/whoz-oss/coday/pull/234), [#233](https://github.com/whoz-oss/coday/issues/233))

### ❤️ Thank You

- vincent-audibert-whoz



## 0.18.3 (2025-10-01)

### 🩹 Fixes

- #220 add OpenAI tool truncation to prevent 128+ tools error ([#221](https://github.com/whoz-oss/coday/pull/221), [#220](https://github.com/whoz-oss/coday/issues/220))
- #225 and #224 select agent in oneshot context ([#228](https://github.com/whoz-oss/coday/pull/228), [#225](https://github.com/whoz-oss/coday/issues/225), [#224](https://github.com/whoz-oss/coday/issues/224), [#227](https://github.com/whoz-oss/coday/issues/227))
- #144 prevent autosaving empty thread ([#226](https://github.com/whoz-oss/coday/pull/226), [#144](https://github.com/whoz-oss/coday/issues/144))
- #222 thread corrupted tool response request ([#223](https://github.com/whoz-oss/coday/pull/223), [#222](https://github.com/whoz-oss/coday/issues/222))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.18.2 (2025-09-26)

### 🚀 Features

- #180 lazy load agents ([#215](https://github.com/whoz-oss/coday/pull/215), [#180](https://github.com/whoz-oss/coday/issues/180))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.18.1 (2025-09-26)

### 🩹 Fixes

- encode and decode eventId ([#213](https://github.com/whoz-oss/coday/pull/213))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.18.0 (2025-09-25)

### 🚀 Features

- issue 174 rewind thread to a user message ([#210](https://github.com/whoz-oss/coday/pull/210), [#174](https://github.com/whoz-oss/coday/issues/174))

### 🩹 Fixes

- issue 180 shorter mcp timeout ([#209](https://github.com/whoz-oss/coday/pull/209), [#180](https://github.com/whoz-oss/coday/issues/180))

### ❤️ Thank You

- vincent-audibert-whoz



## 0.17.0 (2025-09-23)

### 🚀 Features

- issue 175 list threads and projects ([#176](https://github.com/whoz-oss/coday/pull/176))
- issue 177 shorten thread TTL ([#182](https://github.com/whoz-oss/coday/pull/182))
- move emoji left in tab title ([#199](https://github.com/whoz-oss/coday/pull/199))
- add cost config handler ([#186](https://github.com/whoz-oss/coday/pull/186))
- always save threads ([#193](https://github.com/whoz-oss/coday/pull/193))

### 🩹 Fixes

- add robustness in messages initialization ([#167](https://github.com/whoz-oss/coday/pull/167))
- issue 181 config handler ([#184](https://github.com/whoz-oss/coday/pull/184))
- chat textarea missing label ([#191](https://github.com/whoz-oss/coday/pull/191))
- issue 200 stop blinking ([#201](https://github.com/whoz-oss/coday/pull/201), [#200](https://github.com/whoz-oss/coday/issues/200))
- track last connection date for ServerClient timeout ([#196](https://github.com/whoz-oss/coday/pull/196))
- pre release fixes ([#204](https://github.com/whoz-oss/coday/pull/204))

### ❤️ Thank You

- vincent-audibert-whoz











## 0.15.0 (2025-07-29)

### 🚀 Features

- issue 61 add images ([#141](https://github.com/whoz-oss/coday/pull/141))

### 🩹 Fixes

- insufficient write-file-chunk input validation ([#138](https://github.com/whoz-oss/coday/pull/138))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.14.0 (2025-07-01)

### 🩹 Fixes

- incorrect toolResponse creation resulting in lost link to toolRequest ([ae43868](https://github.com/whoz-oss/coday/commit/ae43868))
- incorrect toolResponse creation ([#134](https://github.com/whoz-oss/coday/pull/134))
- compact more than just the strict over-budget ([fbe55bd](https://github.com/whoz-oss/coday/commit/fbe55bd))
- do not overshoot the compacting limits ([0cf188c](https://github.com/whoz-oss/coday/commit/0cf188c))
- too frequent compaction ([#135](https://github.com/whoz-oss/coday/pull/135))

### ❤️ Thank You

- vincent-audibert-whoz
- vincent.audibert



## 0.13.1 (2025-06-25)

### 🚀 Features

- self-review thread compaction ([617ee21](https://github.com/whoz-oss/coday/commit/617ee21))
- various misc fixes or changes ([7939617](https://github.com/whoz-oss/coday/commit/7939617))
- move MCP errors in debug ([e7447ee](https://github.com/whoz-oss/coday/commit/e7447ee))
- reformat queryUser tools description ([cd05bdf](https://github.com/whoz-oss/coday/commit/cd05bdf))

### 🩹 Fixes

- avoid contextWindow overflow by compaction (or last-resort truncation), WIP... ([108fe0f](https://github.com/whoz-oss/coday/commit/108fe0f))
- extract partition function ([71239b9](https://github.com/whoz-oss/coday/commit/71239b9))
- englished comments ([ec272d5](https://github.com/whoz-oss/coday/commit/ec272d5))
- remove redundant tools displayText ([317078b](https://github.com/whoz-oss/coday/commit/317078b))
- remove more redundant displayText ([4aa04b8](https://github.com/whoz-oss/coday/commit/4aa04b8))
- lower chars per token to avoid contextWindow overflow ([e13544c](https://github.com/whoz-oss/coday/commit/e13544c))
- thread truncating for context window ([#129](https://github.com/whoz-oss/coday/pull/129))

### ❤️ Thank You

- vincent-audibert-whoz
- vincent.audibert

## 0.13.0 (2025-06-17)

### 🚀 Features

- Add voice synthesis for agent responses ([#121](https://github.com/whoz-oss/coday/pull/121))
- stats handler ([#126](https://github.com/whoz-oss/coday/pull/126))

### 🩹 Fixes

- stop mcps with thread ([#119](https://github.com/whoz-oss/coday/pull/119))
- silent error on mandatory docs ([#125](https://github.com/whoz-oss/coday/pull/125))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.12.0 (2025-06-16)

### 🚀 Features

- ai providers in coday yaml and free config ([#74](https://github.com/whoz-oss/coday/pull/74))
- #110 implement intelligent rate limiting and throttling for Anthropic API ([#116](https://github.com/whoz-oss/coday/pull/116), [#110](https://github.com/whoz-oss/coday/issues/110))
- #117 optimize Anthropic cache with mobile marker strategy ([#118](https://github.com/whoz-oss/coday/pull/118), [#117](https://github.com/whoz-oss/coday/issues/117))
- separate token info from agent and price ([#120](https://github.com/whoz-oss/coday/pull/120))

### ❤️ Thank You

- vincent-audibert-whoz



## 0.11.0 (2025-06-03)

### 🚀 Features

- add user bio feature with user/project levels for personalized agent context ([#104](https://github.com/whoz-oss/coday/pull/104))
- add transient date/time injection for agent context ([#105](https://github.com/whoz-oss/coday/pull/105))
- #106 add usage logging with daily file granularity ([#108](https://github.com/whoz-oss/coday/pull/108), [#106](https://github.com/whoz-oss/coday/issues/106))

### 🩹 Fixes

- agent selection with multiline input ([#107](https://github.com/whoz-oss/coday/pull/107))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.10.0 (2025-05-23)

### 🚀 Features

- speech-to-text integration for web interface ([#102](https://github.com/whoz-oss/coday/pull/102))
- clean tool logs ([#100](https://github.com/whoz-oss/coday/pull/100))
- expand memory handlers ([#86](https://github.com/whoz-oss/coday/pull/86))
- #58 more generic read file tool ([#101](https://github.com/whoz-oss/coday/pull/101))
- various ux,copy user message, less scroll, logo ([#96](https://github.com/whoz-oss/coday/pull/96))
- bump gemini & sonnet versions ([#97](https://github.com/whoz-oss/coday/pull/97))

### 🩹 Fixes

- put lint back ([#98](https://github.com/whoz-oss/coday/pull/98))

### ❤️ Thank You

- Vincent Palita @vincentpalita-whoz
- vincent-audibert-whoz

## 0.8.0 (2025-05-22)

### 🚀 Features

- #43 create jira ticket ([#70](https://github.com/whoz-oss/coday/pull/70), [#43](https://github.com/whoz-oss/coday/issues/43))

### ❤️ Thank You

- Vincent Palita @vincentpalita-whoz

## 0.7.2 (2025-05-21)

### 🩹 Fixes

- clean agent selection, get rid of dubious and untested logic ([#93](https://github.com/whoz-oss/coday/pull/93))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.7.1 (2025-05-20)

### 🚀 Features

- update dependencies

## 0.7.0 (2025-05-20)

### 🚀 Features

- Display tool request and response events in UI ([#85](https://github.com/whoz-oss/coday/pull/85))

### 🩹 Fixes

- issue 80, agent selection again ([#82](https://github.com/whoz-oss/coday/pull/82))

### ❤️ Thank You

- Vincent Palita @vincentpalita-whoz

## 0.6.1 (2025-05-20)

### 🚀 Features

- issue 65 ai tools splitting 2 ([#83](https://github.com/whoz-oss/coday/pull/83))
- #87 update nx to 21.0.3 ([#88](https://github.com/whoz-oss/coday/pull/88), [#87](https://github.com/whoz-oss/coday/issues/87))

### 🩹 Fixes

- remove too early default case in agent selection ([#81](https://github.com/whoz-oss/coday/pull/81))
- agent selection from thread ([#78](https://github.com/whoz-oss/coday/pull/78))

### ❤️ Thank You

- c-monot-whoz
- vincent-audibert-whoz

## 0.6.0 (2025-04-28)

### 🚀 Features

- jira count tool and lazy laod the jiraFieldMappingDescription ([#9](https://github.com/whoz-oss/coday/pull/9))
- add copy button for agent responses in web UI ([#60](https://github.com/whoz-oss/coday/pull/60), [#62](https://github.com/whoz-oss/coday/pull/62))
- #49 Support MCP Inspector debug mode as separate process (not as tool server) ([#55](https://github.com/whoz-oss/coday/pull/55), [#49](https://github.com/whoz-oss/coday/issues/49))

### 🩹 Fixes

- do not write silently the default coday.yaml file ([#73](https://github.com/whoz-oss/coday/pull/73))
- textarea component default value not lost to history functionality ([#56](https://github.com/whoz-oss/coday/pull/56))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.5.1 (2025-04-08)

### 🩹 Fixes

- integration config lost when editing MCP config ([#39](https://github.com/whoz-oss/coday/pull/39))

### ❤️ Thank You

- vincent-audibert-whoz

## 0.5.0 (2025-04-08)

### 🚀 Features

- add web UI options ([#31](https://github.com/whoz-oss/coday/pull/31))
- add MCP first integration ([#29](https://github.com/whoz-oss/coday/pull/29))

### 🩹 Fixes

- tweak the pdf-parse import as lib not ESM ([#37](https://github.com/whoz-oss/coday/pull/37))

### ❤️ Thank You

- dpalita-whoz @dpalita-whoz
- vincent-audibert-whoz

## 0.4.0 (2025-03-25)

### 🚀 Features

- 27 allow to inject agent definitions from outside the project

### 🩹 Fixes

- JIRA tools init is cached
- Fix release
- improve tool creation with error logs

### ❤️ Thank You

- Vincent Palita
- vincent-audibert-whoz
- vincent.audibert

## 0.3.4 (2025-03-20)

### 🩹 Fixes

- JIRA tools init is cached
- Fix release

### ❤️ Thank You

- Vincent Palita
- vincent-audibert-whoz
- vincent.audibert

## 0.3.3 (2025-03-20)

### 🩹 Fixes

- Release app in GitHub Actions workflow ([ddeb62b](https://github.com/whoz-oss/coday/commit/ddeb62b))

### ❤️ Thank You

- Vincent Palita

## 0.3.2 (2025-03-20)

### 🩹 Fixes

- update the last connected date on user message + 8h inactivity allowed ([83aafb1](https://github.com/whoz-oss/coday/commit/83aafb1))
- update the last connected date ([#19](https://github.com/whoz-oss/coday/pull/19))
- JIRA tools selectables as other tools ([8707143](https://github.com/whoz-oss/coday/commit/8707143))
- JIRA tools selectables as other tools ([#20](https://github.com/whoz-oss/coday/pull/20))

### ❤️ Thank You

- vincent-audibert-whoz
- vincent.audibert

## 0.3.1 (2025-03-19)

### 🚀 Features

- add default agent per user and project ([546ab6e](https://github.com/whoz-oss/coday/commit/546ab6e))

### 🩹 Fixes

- remove un-necessary error log on optional `/agents` folders ([ae95c6e](https://github.com/whoz-oss/coday/commit/ae95c6e))
- add logs in ai.client.ts and implementations. ([9df6783](https://github.com/whoz-oss/coday/commit/9df6783))
- better error logs ([b829418](https://github.com/whoz-oss/coday/commit/b829418))
- improve logs ([820484f](https://github.com/whoz-oss/coday/commit/820484f))
- add "-f" option in project.json to allow removal of not found package.json file ([0260f91](https://github.com/whoz-oss/coday/commit/0260f91))

### ❤️ Thank You

- Vincent Palita
- vincent-audibert-whoz
- vincent.audibert

## 0.3.0 (2025-03-18)

### 🚀 Features

- add debug capabilities ([dbc5b53](https://github.com/whoz-oss/coday/commit/dbc5b53))

### ❤️ Thank You

- Vincent Palita

## 0.2.0 (2025-03-11)

### 🚀 Features

- Add AiThread forking mechanism with agent delegation support ([2d072d3](https://github.com/whoz-oss/coday/commit/2d072d3))
- allow AiThreads to be forked and price-merged. ([e37c1f2](https://github.com/whoz-oss/coday/commit/e37c1f2))
- open delegate tool ([5223bbb](https://github.com/whoz-oss/coday/commit/5223bbb))
- add Project Manager agent ([8698ae5](https://github.com/whoz-oss/coday/commit/8698ae5))
- add agent docs ([3778984](https://github.com/whoz-oss/coday/commit/3778984))
- move to sonnet 3.7, not thinking yet ([56c72de](https://github.com/whoz-oss/coday/commit/56c72de))
- init context simplification ([7a02fb1](https://github.com/whoz-oss/coday/commit/7a02fb1))
- move delegate tool declaration ([6b6f310](https://github.com/whoz-oss/coday/commit/6b6f310))
- fix delegation attempt, to test... ([c1f7774](https://github.com/whoz-oss/coday/commit/c1f7774))
- formatting... ([8b8bfa6](https://github.com/whoz-oss/coday/commit/8b8bfa6))
- multi-agent foundations ([10afdf0](https://github.com/whoz-oss/coday/commit/10afdf0))
- add `--local` option to take the repo clone folder name as the project name ([87a6c1d](https://github.com/whoz-oss/coday/commit/87a6c1d))
- add `--local` option to auto-select the project ([1471658](https://github.com/whoz-oss/coday/commit/1471658))
- allow agents to be defined outside of `coday.yaml` ([0f3d494](https://github.com/whoz-oss/coday/commit/0f3d494))
- allow agents to be defined outside of `coday.yaml` ([1e82fe7](https://github.com/whoz-oss/coday/commit/1e82fe7))

### 🩹 Fixes

- manage aithread runStatus for delegation ([db67157](https://github.com/whoz-oss/coday/commit/db67157))

### ❤️ Thank You

- vincent-audibert-whoz
- vincent.audibert

## 0.1.0 (2025-03-03)

### 🚀 Features

- bump dependencies & upgrade claude-sonnet to 3.7 ([72dd074](https://github.com/whoz-oss/coday/commit/72dd074))
- bump repository to 0.0.7 ([60a21e1](https://github.com/whoz-oss/coday/commit/60a21e1))
- enable jira global research ([#2](https://github.com/whoz-oss/coday/pull/2))

### ❤️ Thank You

- c-monot-whoz
- Vincent Palita

## 0.0.1-7 (2025-02-28)

### 🚀 Features

- bump repository to 0.0.7 ([60a21e1](https://github.com/whoz-oss/coday/commit/60a21e1))

### ❤️ Thank You

- Vincent Palita

## 0.0.1-6 (2025-02-28)

### 🚀 Features

- bump dependencies & upgrade claude-sonnet to 3.7 ([72dd074](https://github.com/whoz-oss/coday/commit/72dd074))

### ❤️ Thank You

- Vincent Palita

## 0.0.1-5 (2025-02-04)

### 🚀 Features

- add capability to use a localLlm
- enable async tools to provide fetched data when we build the tool, implement a search-jira-ticket function to enable global research on jira
- reduce the number of tickets fetched
- select tools per agent depending on their declared integrations setting
- **jira:** enable add comment on ticket

### 🩹 Fixes

- handle default integrations on agent definitions
- better display of help
- **nx:** remove no_auth from web serve target
- **terminal:** make it work with cjs

### ❤️ Thank You

- Charles Monot
- Vincent Audibert
- Vincent Palita
- vincent.audibert

## 0.0.1-4 (2024-12-18)

### 🚀 Features

- **root:** add nx release

### ❤️ Thank You

- Vincent Palita

## 0.0.1-3 (2024-12-16)

This was a version bump only, there were no code changes.

## 0.0.1-2 (2024-12-16)

This was a version bump only, there were no code changes.

## 0.0.1-1 (2024-12-16)

This was a version bump only, there were no code changes.

## 0.0.1-0 (2024-12-16)

### 🚀 Features

- **coday.yaml:** add raw agents for testing
- **log:** log in frontend and backend to better diagnose the spurious disconnection and loss of context
- **thread:** add autosave

### ❤️ Thank You

- vincent.audibert

