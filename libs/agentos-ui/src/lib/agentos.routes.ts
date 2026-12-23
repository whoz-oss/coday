import { Route } from '@angular/router'
import { MemberItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { ROUTE_MINIMUM_ROLE } from './components/namespace-settings-layout/namespace-settings-access'
import { agentosReadyGuard } from './guards/agentos-ready.guard'
import { namespaceRoleGuard } from './guards/namespace-role.guard'
import { namespaceSettingsRedirect } from './guards/namespace-settings-redirect'
import { PLATFORM_ROW_INSPECT, platformAdminGuard } from './guards/platform-admin.guard'
import { unsentDraftGuard } from './guards/unsent-draft.guard'

/** Forms and launch of the namespace settings: their section is open to a Member, they are not. */
const MAINTAINER_ONLY = { [ROUTE_MINIMUM_ROLE]: MemberItemRoleEnum.MAINTAINER }

export const AGENTOS_ROUTES: Route[] = [
  {
    // OAuth popup callback — standalone route outside the AgentOS shell.
    // The popup window does not need the full layout; it bootstraps, sends postMessage, and closes.
    path: 'oauth/callback',
    loadComponent: () =>
      import('./components/oauth-callback/oauth-callback.component').then((m) => m.OAuthCallbackComponent),
  },
  {
    path: '',
    loadComponent: () =>
      import('./components/agentos-shell/agentos-shell.component').then((m) => m.AgentosShellComponent),
    children: [
      // --- Cases (own full-height shell with sidebar layout) ---
      {
        path: 'home',
        canActivate: [agentosReadyGuard],
        // Case, new case and namespace changes are query param navigations on this route: guard them too (#1788).
        canDeactivate: [unsentDraftGuard],
        runGuardsAndResolvers: 'paramsOrQueryParamsChange',
        loadComponent: () => import('./components/case-shell/case-shell.component').then((m) => m.CaseShellComponent),
      },
      {
        path: '',
        loadComponent: () => import('./components/layout/layout.component').then((m) => m.LayoutComponent),
        children: [
          // IMPORTANT: static-prefix routes (namespaces, admin, me) must come before
          // parametric :namespaceId routes. Angular matches children in order — the
          // first match wins, so "admin/agent-configs/new" would otherwise be swallowed
          // by ":namespaceId/agent-configs/new" with namespaceId="admin".

          // --- Namespace CRUD ---
          {
            path: 'namespaces/new',
            canActivate: [agentosReadyGuard],
            loadComponent: () =>
              import('./components/namespace-form/namespace-form.component').then((m) => m.NamespaceFormComponent),
          },
          {
            // Legacy URL: edit now lives in the namespace settings shell (`:namespaceId/edit`).
            path: 'namespaces/:namespaceId/edit',
            redirectTo: '/agentos/:namespaceId/edit',
          },
          {
            path: 'namespaces',
            canActivate: [agentosReadyGuard],
            loadComponent: () =>
              import('./components/namespace-list/namespace-list.component').then((m) => m.NamespaceListComponent),
          },
          // --- Admin settings shell ---
          // Keep this static route before :namespaceId so "admin" is never treated as a namespace.
          {
            path: 'admin',
            canActivate: [agentosReadyGuard],
            canActivateChild: [platformAdminGuard],
            loadComponent: () =>
              import('./components/admin-settings-layout/admin-settings-layout.component').then(
                (m) => m.AdminSettingsLayoutComponent
              ),
            children: [
              { path: '', redirectTo: 'users', pathMatch: 'full' },
              // --- Admin: Notifications (channels, types, defaults) ---
              {
                path: 'notifications',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/admin-notifications/admin-notifications.component').then(
                    (m) => m.AdminNotificationsComponent
                  ),
              },
              // --- Admin: Effective configuration (read-only) ---
              {
                path: 'configuration',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-configuration/platform-configuration.component').then(
                    (m) => m.PlatformConfigurationComponent
                  ),
              },
              // --- Admin: Filesystem config caches ---
              {
                path: 'caches',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-caches/platform-caches.component').then(
                    (m) => m.PlatformCachesComponent
                  ),
              },
              // --- Admin: Tool invoke (debug) ---
              {
                path: 'tool-invoke',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/tool-invoke/tool-invoke.component').then((m) => m.ToolInvokeComponent),
              },
              // --- Admin: Users ---
              {
                path: 'users/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/user-form/user-form.component').then((m) => m.UserFormComponent),
              },
              {
                path: 'users/:userId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/user-form/user-form.component').then((m) => m.UserFormComponent),
              },
              {
                path: 'users',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/admin-users-groups/admin-users-groups.component').then(
                    (m) => m.AdminUsersGroupsComponent
                  ),
              },
              // --- Admin: Platform Integration Configs ---
              {
                path: 'integration-configs/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/integration-form/integration-form.component').then(
                    (m) => m.IntegrationFormComponent
                  ),
              },
              {
                path: 'integration-configs/:integrationId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/integration-form/integration-form.component').then(
                    (m) => m.IntegrationFormComponent
                  ),
              },
              {
                path: 'integration-configs',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-integration-configs/platform-integration-configs.component').then(
                    (m) => m.PlatformIntegrationConfigsComponent
                  ),
              },
              // --- Admin: Platform Scheduled Prompts ---
              {
                path: 'scheduled-prompts/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/scheduled-prompt-form/scheduled-prompt-form.component').then(
                    (m) => m.ScheduledPromptFormComponent
                  ),
              },
              {
                path: 'scheduled-prompts/:scheduledPromptId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/scheduled-prompt-form/scheduled-prompt-form.component').then(
                    (m) => m.ScheduledPromptFormComponent
                  ),
              },
              {
                path: 'scheduled-prompts',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-scheduled-prompts/platform-scheduled-prompts.component').then(
                    (m) => m.PlatformScheduledPromptsComponent
                  ),
              },
              // --- Admin: Platform Prompts ---
              {
                path: 'prompts/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/prompt-form/prompt-form.component').then((m) => m.PromptFormComponent),
              },
              {
                path: 'prompts/:promptId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/prompt-form/prompt-form.component').then((m) => m.PromptFormComponent),
              },
              {
                path: 'prompts/:promptId/inspect',
                canActivate: [agentosReadyGuard],
                data: { [PLATFORM_ROW_INSPECT]: true },
                loadComponent: () =>
                  import('./components/prompt-inspect/prompt-inspect.component').then((m) => m.PromptInspectComponent),
              },
              {
                path: 'prompts',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-prompts/platform-prompts.component').then(
                    (m) => m.PlatformPromptsComponent
                  ),
              },
              // --- Admin: Platform AI Providers ---
              {
                path: 'ai-providers/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-provider-form/ai-provider-form.component').then(
                    (m) => m.AiProviderFormComponent
                  ),
              },
              {
                path: 'ai-providers/:aiProviderId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-provider-form/ai-provider-form.component').then(
                    (m) => m.AiProviderFormComponent
                  ),
              },
              {
                path: 'ai-providers',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-ai-providers/platform-ai-providers.component').then(
                    (m) => m.PlatformAiProvidersComponent
                  ),
              },
              // --- Admin: Platform Auth Settings ---
              {
                path: 'auth-settings/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/auth-setting-form/auth-setting-form.component').then(
                    (m) => m.AuthSettingFormComponent
                  ),
              },
              {
                path: 'auth-settings/:authSettingId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/auth-setting-form/auth-setting-form.component').then(
                    (m) => m.AuthSettingFormComponent
                  ),
              },
              {
                path: 'auth-settings',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-auth-settings/platform-auth-settings.component').then(
                    (m) => m.PlatformAuthSettingsComponent
                  ),
              },
              // --- Admin: Platform AI Models ---
              {
                path: 'ai-models/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-model-form/ai-model-form.component').then((m) => m.AiModelFormComponent),
              },
              {
                path: 'ai-models/:modelId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-model-form/ai-model-form.component').then((m) => m.AiModelFormComponent),
              },
              {
                path: 'ai-models',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-ai-models/platform-ai-models.component').then(
                    (m) => m.PlatformAiModelsComponent
                  ),
              },
              // --- Admin: Platform Skills ---
              {
                path: 'skills/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/skill-form/skill-form.component').then((m) => m.SkillFormComponent),
              },
              {
                path: 'skills/:skillId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/skill-form/skill-form.component').then((m) => m.SkillFormComponent),
              },
              {
                path: 'skills/:skillId/inspect',
                canActivate: [agentosReadyGuard],
                data: { [PLATFORM_ROW_INSPECT]: true },
                loadComponent: () =>
                  import('./components/skill-inspect/skill-inspect.component').then((m) => m.SkillInspectComponent),
              },
              {
                path: 'skills',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-skills/platform-skills.component').then(
                    (m) => m.PlatformSkillsComponent
                  ),
              },

              // --- Admin: Platform Agent Configs ---
              {
                path: 'agent-configs/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/agent-config-form/agent-config-form.component').then(
                    (m) => m.AgentConfigFormComponent
                  ),
              },
              {
                path: 'agent-configs/:agentConfigId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/agent-config-form/agent-config-form.component').then(
                    (m) => m.AgentConfigFormComponent
                  ),
              },
              {
                path: 'agent-configs/:agentConfigId/inspect',
                canActivate: [agentosReadyGuard],
                data: { [PLATFORM_ROW_INSPECT]: true },
                loadComponent: () =>
                  import('./components/agent-config-inspect/agent-config-inspect.component').then(
                    (m) => m.AgentConfigInspectComponent
                  ),
              },
              {
                path: 'agent-configs',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/platform-agent-configs/platform-agent-configs.component').then(
                    (m) => m.PlatformAgentConfigsComponent
                  ),
              },
            ],
          },
          // --- User profile ---
          {
            // Legacy URL: the notification preferences live in the user settings (#2016).
            path: 'notifications',
            redirectTo: '/user',
            pathMatch: 'full',
          },
          {
            path: 'me',
            canActivate: [agentosReadyGuard],
            loadComponent: () =>
              import('./components/user-profile/user-profile.component').then((m) => m.UserProfileComponent),
          },
          {
            path: 'user',
            canActivate: [agentosReadyGuard],
            loadComponent: () =>
              import('./components/user-profile/user-profile.component').then((m) => m.UserProfileComponent),
          },
          // --- Project settings (#2121) ---
          // A static prefix, before :namespaceId: "projects" is never a namespace.
          {
            path: 'projects/:projectId',
            canActivate: [agentosReadyGuard],
            loadComponent: () =>
              import('./components/project-settings/project-settings.component').then(
                (m) => m.ProjectSettingsComponent
              ),
          },
          // --- Namespace settings shell ---
          // Preserve the established URLs while rendering all namespace-scoped pages
          // inside a shared settings navigation shell.
          {
            path: ':namespaceId',
            canActivateChild: [namespaceRoleGuard],
            loadComponent: () =>
              import('./components/namespace-settings-layout/namespace-settings-layout.component').then(
                (m) => m.NamespaceSettingsLayoutComponent
              ),
            children: [
              // `/:namespaceId` alone is the target of the topbar "Namespace settings" link.
              { path: '', redirectTo: namespaceSettingsRedirect, pathMatch: 'full' },
              // --- Namespace details (edit form) ---
              {
                path: 'edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-form/namespace-form.component').then((m) => m.NamespaceFormComponent),
              },
              // --- Namespace files (full-page document space) ---
              {
                path: 'files',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-files/namespace-files.component').then(
                    (m) => m.NamespaceFilesComponent
                  ),
              },
              // --- Auth Settings ---
              {
                path: 'auth-settings/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/auth-setting-form/auth-setting-form.component').then(
                    (m) => m.AuthSettingFormComponent
                  ),
              },
              {
                path: 'auth-settings/:authSettingId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/auth-setting-form/auth-setting-form.component').then(
                    (m) => m.AuthSettingFormComponent
                  ),
              },
              {
                path: 'auth-settings',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/auth-settings-all-scopes/auth-settings-all-scopes.component').then(
                    (m) => m.AuthSettingsAllScopesComponent
                  ),
              },
              // --- Integrations ---
              {
                path: 'integrations/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/integration-form/integration-form.component').then(
                    (m) => m.IntegrationFormComponent
                  ),
              },
              {
                path: 'integrations/:integrationId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/integration-form/integration-form.component').then(
                    (m) => m.IntegrationFormComponent
                  ),
              },
              {
                path: 'integrations/:integrationId/view',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/integration-config-view/integration-config-view.component').then(
                    (m) => m.IntegrationConfigViewComponent
                  ),
              },
              {
                path: 'integrations',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/integrations-all-scopes/integrations-all-scopes.component').then(
                    (m) => m.IntegrationsAllScopesComponent
                  ),
              },
              // --- AI Providers ---
              {
                path: 'ai-providers/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-provider-form/ai-provider-form.component').then(
                    (m) => m.AiProviderFormComponent
                  ),
              },
              {
                path: 'ai-providers/:aiProviderId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-provider-form/ai-provider-form.component').then(
                    (m) => m.AiProviderFormComponent
                  ),
              },
              {
                path: 'ai-providers',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-providers-all-scopes/ai-providers-all-scopes.component').then(
                    (m) => m.AiProvidersAllScopesComponent
                  ),
              },
              // --- AI models ---
              {
                path: 'ai-models/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-model-form/ai-model-form.component').then((m) => m.AiModelFormComponent),
              },
              {
                path: 'ai-models/:modelId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/ai-model-form/ai-model-form.component').then((m) => m.AiModelFormComponent),
              },
              {
                path: 'ai-models',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-ai-models/namespace-ai-models.component').then(
                    (m) => m.NamespaceAiModelsComponent
                  ),
              },
              {
                path: 'usage',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-usage/namespace-usage.component').then(
                    (m) => m.NamespaceUsageComponent
                  ),
              },
              {
                path: 'cost',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-cost/namespace-cost.component').then((m) => m.NamespaceCostComponent),
              },
              // --- Scheduled Prompts ---
              {
                path: 'scheduled-prompts/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/scheduled-prompt-form/scheduled-prompt-form.component').then(
                    (m) => m.ScheduledPromptFormComponent
                  ),
              },
              {
                path: 'scheduled-prompts/:scheduledPromptId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/scheduled-prompt-form/scheduled-prompt-form.component').then(
                    (m) => m.ScheduledPromptFormComponent
                  ),
              },
              {
                path: 'scheduled-prompts',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/scheduled-prompt-list/scheduled-prompt-list.component').then(
                    (m) => m.ScheduledPromptListComponent
                  ),
              },
              // --- Prompts ---
              {
                path: 'prompts/new',
                canActivate: [agentosReadyGuard],
                data: MAINTAINER_ONLY,
                loadComponent: () =>
                  import('./components/prompt-form/prompt-form.component').then((m) => m.PromptFormComponent),
              },
              {
                path: 'prompts/:promptId/edit',
                canActivate: [agentosReadyGuard],
                data: MAINTAINER_ONLY,
                loadComponent: () =>
                  import('./components/prompt-form/prompt-form.component').then((m) => m.PromptFormComponent),
              },
              {
                path: 'prompts/:promptId/inspect',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/prompt-inspect/prompt-inspect.component').then((m) => m.PromptInspectComponent),
              },
              {
                path: 'prompts',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-prompts/namespace-prompts.component').then(
                    (m) => m.NamespacePromptsComponent
                  ),
              },
              // --- Skills ---
              {
                path: 'skills/new',
                canActivate: [agentosReadyGuard],
                data: MAINTAINER_ONLY,
                loadComponent: () =>
                  import('./components/skill-form/skill-form.component').then((m) => m.SkillFormComponent),
              },
              {
                path: 'skills/:skillId/edit',
                canActivate: [agentosReadyGuard],
                data: MAINTAINER_ONLY,
                loadComponent: () =>
                  import('./components/skill-form/skill-form.component').then((m) => m.SkillFormComponent),
              },
              {
                path: 'skills/:skillId/inspect',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/skill-inspect/skill-inspect.component').then((m) => m.SkillInspectComponent),
              },
              {
                path: 'skills',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-skills/namespace-skills.component').then(
                    (m) => m.NamespaceSkillsComponent
                  ),
              },

              // --- Agent Configs ---
              {
                path: 'agent-configs/new',
                canActivate: [agentosReadyGuard],
                data: MAINTAINER_ONLY,
                loadComponent: () =>
                  import('./components/agent-config-form/agent-config-form.component').then(
                    (m) => m.AgentConfigFormComponent
                  ),
              },
              {
                path: 'agent-configs/:agentConfigId/edit',
                canActivate: [agentosReadyGuard],
                data: MAINTAINER_ONLY,
                loadComponent: () =>
                  import('./components/agent-config-form/agent-config-form.component').then(
                    (m) => m.AgentConfigFormComponent
                  ),
              },
              {
                path: 'agent-configs/:agentConfigId/inspect',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/agent-config-inspect/agent-config-inspect.component').then(
                    (m) => m.AgentConfigInspectComponent
                  ),
              },
              {
                path: 'agent-configs/:agentConfigId/launch',
                canActivate: [agentosReadyGuard],
                data: MAINTAINER_ONLY,
                loadComponent: () =>
                  import('./components/agent-config-launch/agent-config-launch.component').then(
                    (m) => m.AgentConfigLaunchComponent
                  ),
              },
              {
                path: 'agent-configs',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-agent-configs/namespace-agent-configs.component').then(
                    (m) => m.NamespaceAgentConfigsComponent
                  ),
              },
              // --- User Groups ---
              {
                path: 'user-groups/new',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/user-group-form/user-group-form.component').then(
                    (m) => m.UserGroupFormComponent
                  ),
              },
              {
                path: 'user-groups/:userGroupId/edit',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/user-group-form/user-group-form.component').then(
                    (m) => m.UserGroupFormComponent
                  ),
              },
              {
                path: 'user-groups',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-user-groups/namespace-user-groups.component').then(
                    (m) => m.NamespaceUserGroupsComponent
                  ),
              },
              // --- Tool Invoke (namespace-scoped) ---
              {
                path: 'tool-invoke',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/tool-invoke/tool-invoke.component').then((m) => m.ToolInvokeComponent),
              },
              // --- Git repository ---
              {
                path: 'git',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-git/namespace-git.component').then((m) => m.NamespaceGitComponent),
              },
              // --- Members ---
              {
                path: 'members',
                canActivate: [agentosReadyGuard],
                loadComponent: () =>
                  import('./components/namespace-members/namespace-members.component').then(
                    (m) => m.NamespaceMembersComponent
                  ),
              },
            ],
          },
          {
            path: '',
            redirectTo: 'namespaces',
            pathMatch: 'full',
          },
        ],
      },
    ],
  },
]
