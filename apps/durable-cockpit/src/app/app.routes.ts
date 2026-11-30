import { Routes } from '@angular/router'
import { AdminComponent } from './features/admin/admin.component'

export const routes: Routes = [
  { path: '', pathMatch: 'full', redirectTo: 'watches' },
  {
    path: 'watches',
    loadComponent: () => import('./features/watches/watch-list.component').then((m) => m.WatchListComponent),
    title: 'Watches · coday-durable',
  },
  {
    path: 'watches/new',
    loadComponent: () => import('./features/watch-form/watch-form.component').then((m) => m.WatchFormComponent),
    title: 'New watch · coday-durable',
  },
  {
    path: 'watches/:id/edit',
    loadComponent: () => import('./features/watch-form/watch-form.component').then((m) => m.WatchFormComponent),
    title: 'Edit watch · coday-durable',
  },
  {
    path: 'watches/:id',
    loadComponent: () => import('./features/watch-detail/watch-detail.component').then((m) => m.WatchDetailComponent),
    title: 'Watch · coday-durable',
  },
  {
    path: 'connections',
    loadComponent: () => import('./features/connections/connections.component').then((m) => m.ConnectionsComponent),
    title: 'Connections · coday-durable',
  },
  {
    path: 'admin',
    component: AdminComponent,
    title: 'Admin · coday-durable',
  },
  {
    path: 'incidents/:id',
    loadComponent: () => import('./features/incident/incident.component').then((m) => m.IncidentComponent),
    title: 'Incident · coday-durable',
  },
  { path: '**', redirectTo: 'watches' },
]
