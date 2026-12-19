import { Routes } from '@angular/router'
import { operatorOnly } from './core/role'
import { AdminComponent } from './features/admin/admin.component'

export const routes: Routes = [
  { path: '', pathMatch: 'full', redirectTo: 'watches' },
  {
    path: 'watches',
    canMatch: [operatorOnly],
    loadComponent: () => import('./features/watches/watch-list.component').then((m) => m.WatchListComponent),
    title: 'Watches · coday-durable',
  },
  {
    path: 'watches/new',
    canMatch: [operatorOnly],
    loadComponent: () => import('./features/watch-form/watch-form.component').then((m) => m.WatchFormComponent),
    title: 'New watch · coday-durable',
  },
  {
    path: 'watches/:id/edit',
    canMatch: [operatorOnly],
    loadComponent: () => import('./features/watch-form/watch-form.component').then((m) => m.WatchFormComponent),
    title: 'Edit watch · coday-durable',
  },
  {
    path: 'watches/:id',
    canMatch: [operatorOnly],
    loadComponent: () => import('./features/watch-detail/watch-detail.component').then((m) => m.WatchDetailComponent),
    title: 'Watch · coday-durable',
  },
  {
    path: 'connections',
    canMatch: [operatorOnly],
    loadComponent: () => import('./features/connections/connections.component').then((m) => m.ConnectionsComponent),
    title: 'Connections · coday-durable',
  },
  {
    path: 'admin',
    canMatch: [operatorOnly],
    component: AdminComponent,
    title: 'Admin · coday-durable',
  },
  {
    path: 'incidents/:id',
    canMatch: [operatorOnly],
    loadComponent: () => import('./features/incident/incident.component').then((m) => m.IncidentComponent),
    title: 'Incident · coday-durable',
  },
  {
    path: 'activity',
    loadComponent: () => import('./features/activity/activity.component').then((m) => m.ActivityComponent),
    title: 'Activity · coday-durable',
  },
  { path: '**', redirectTo: 'watches' },
]
